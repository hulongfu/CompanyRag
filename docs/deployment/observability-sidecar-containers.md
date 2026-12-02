# 可观测性旁路容器的作用与不启动的影响

**适用范围**：`docker-compose.yml` 中除 `app` 之外的三个服务 —— `prometheus`、`alertmanager`、`grafana`。
**核实方式**：本文所有结论均来自对当前运行容器的实测（`promtool` 级别的接口对账见文末「实测取证」小节），不是按配置文件推测。

---

## 一、一句话结论

| 容器 | 作用 | 不启动对**业务功能**的影响 | 不启动对**运维能力**的影响 |
| --- | --- | --- | --- |
| `company-rag-app` | 业务本体（RAG 全链路 + REST API） | 全站不可用 | —— |
| `company-rag-prometheus` | 每 15s 抓取 app 指标存入时序库，并**评估 15 条告警规则** | **零影响** | 指标不再落盘、**所有告警静默失效** |
| `company-rag-alertmanager` | 接收 Prometheus 告警，去重/分组后经 QQ 邮箱发出 | **零影响** | 规则仍会触发，但**没人收到通知** |
| `company-rag-grafana` | 指标可视化看板（当前未配置任何数据源与看板） | **零影响** | 只能靠 `curl` / PromQL 看指标 |

**核心结论**：这三个是「旁路」（sidecar）性质的可观测性组件，`app` 与它们之间**没有任何运行期依赖** —— 三者全部停掉，`app` 的接口、检索、文档入库、Agent 审批链路全部照常工作。代价是**故障发生时你不会知道**。

---

## 二、依赖方向：为什么停掉它们不影响业务

```
                      拉取指标（HTTP GET app:9081/actuator/prometheus）
   ┌───────────────┐
   │  prometheus   │───────────────────────┐
   └───────────────┘                       │
        ▲  推送告警（alertmanager:9093）    │
        │                                  ▼
   ┌─────────────────┐              ┌─────────────┐
   │  alertmanager   │              │     app     │──► pgvector-1 (docker_default 网络)
   └─────────────────┘              └─────────────┘──► redis-1
        │  SMTP 465 邮件
        ▼
     QQ 邮箱

   ┌─────────────┐  查询 PromQL（浏览器侧，容器间无连接）
   │   grafana   │──► prometheus:9090
   └─────────────┘
```

三条关键事实（已在 `docker-compose.yml` 中逐条核对）：

1. **`app` 服务没有 `depends_on`**：它不声明任何依赖，compose 不会因为它依赖谁而阻止启动。
2. **数据流向是单向拉取**：Prometheus 主动 `GET app:9081/actuator/prometheus`（`prometheus.yml:16-21`）。app 侧只是被动暴露一个 HTTP 端点，**不感知有没有人来抓**。
3. **唯一的 `depends_on` 是 `alertmanager → prometheus`**（`docker-compose.yml:128-129`），方向是「告警发送方依赖规则评估方」，与 app 无关。

> 反过来说：`app` 挂了，Prometheus 会检测到并告警；Prometheus 挂了，`app` 完全无感。**监控是被监控者的观察者，不是它的依赖**。

---

## 三、逐个容器详解

### 3.1 `company-rag-prometheus` —— 指标存储 + 告警规则评估器

| 项 | 值 |
| --- | --- |
| 镜像 | `prom/prometheus:v2.53.1` |
| 端口 | 宿主 `9090` → 容器 `9090` |
| 挂载 | `prometheus.yml` → `/etc/prometheus/prometheus.yml`；`prometheus-rules.yml` → `/etc/prometheus/rules.yml`；卷 `promdata:/prometheus` |
| 抓取 | job `company-rag`，`app:9081`，路径 `/actuator/prometheus`，间隔 15s |
| 重启策略 | `unless-stopped` |

它承担**两件独立的事**，这也是它最容易被低估的地方：

1. **时序数据库**：把 app 暴露的 Micrometer 指标持久化到 `promdata` 卷（默认保留 15 天）。历史趋势、容量分析、事后复盘全靠它。
2. **告警规则评估器**：每 15s 对 `prometheus-rules.yml` 里的规则求值。当前实测加载 **5 个规则组 / 15 条告警**：

| 规则组 | 覆盖的告警 | 严重级 |
| --- | --- | --- |
| `company-rag-availability` | 实例宕机 `CompanyRagInstanceDown`、长时间无流量、向量化熔断器持续拒绝 | critical / warning |
| `company-rag-performance` | LLM P95 > 30s、RAG 请求 P95 > 40s | warning |
| `company-rag-capacity` | 限流触发频繁、缓存命中率 < 20% | warning |
| `company-rag-tool-approval` | 审批积压过高、积压指标不可信、超时自动拒绝占比过高、续跑连续失败、续跑尝试次数偏高、平均等待过长、缺 toolCallId 精度降级 | critical / warning |
| `company-rag-document-pipeline` | 文档入库步骤失败率 > 50% | critical |

#### 不启动的影响

- **业务侧**：完全无感，零影响。
- **运维侧（关键）**：
  - 上面 15 条告警**全部静默失效**。注意「静默」二字 —— 系统不会有任何报错提示你「监控挂了」，这是最危险的失效形态。`prometheus-rules.yml` 里为审批域专门写过的教训在这里同样适用：**「测不到」和「没问题」在告警层面长得一模一样**。
  - `CompanyRagInstanceDown`（app 宕机告警）**依赖 Prometheus 自身存活**，Prometheus 停了它就不可能触发 —— 监控者本身没有被监控，属已知盲区。
  - `promdata` 里的历史数据**不会丢**（卷独立），重启后继续累积，但停机窗口内是数据空洞。
  - 注意 `scripts/check-alert-metrics.sh`（指标名自检门禁）**不依赖 Prometheus**，它直连 `app:9081/actuator/prometheus`。所以这个脚本给绿灯**不能证明 Prometheus 在跑**。

### 3.2 `company-rag-alertmanager` —— 告警去重、分组与邮件投递

| 项 | 值 |
| --- | --- |
| 镜像 | `prom/alertmanager:v0.27.0` |
| 端口 | 宿主 `9093` → 容器 `9093` |
| 挂载 | `alertmanager.yml` → `/etc/alertmanager/alertmanager.yml.tmpl`（只读模板）；`alertmanager-entrypoint.sh` → 渲染脚本 |
| 通知渠道 | QQ 邮箱 SMTP `smtp.qq.com:465`（隐式 TLS），收件人取 `.env` 的 `SMTP_TO` |
| 路由 | `group_by: [alertname, app]`；`group_wait 30s` / `group_interval 5m` / `repeat_interval 4h` |
| 重启策略 | `unless-stopped` |

**为什么需要一个独立容器**，而不是让 Prometheus 直接发邮件：

1. **去重与抑制**：同一告警持续触发时，按 `repeat_interval: 4h` 冷却，避免告警风暴刷屏邮箱。
2. **分组**：同一时间窗内的同类告警合并成一封（`group_wait: 30s`）。
3. **凭据隔离**：SMTP 授权码不能出现在 `docker inspect` 的命令行里，故配置以 `.tmpl` 只读挂载、由 `alertmanager-entrypoint.sh` 在容器内渲染到 `/tmp` 后再启动。Alertmanager 自身不展开 `${VAR}`，直接把 `.env` 的值当字面量用户名提交，QQ 会回 `535 Login fail` 且不提示根因 —— 这是这套模板机制存在的唯一原因。

#### 不启动的影响

- **业务侧**：零影响。
- **运维侧**：
  - Prometheus **仍然照常评估规则**，告警状态照常变成 `firing`，在 Prometheus UI 的 Alerts 页面能看到。
  - 但**没有任何人会被通知到**，实际效果等同于「告警存在但等于没有」—— 除非有人主动去开 Prometheus UI 盯着。
  - Prometheus 日志会持续打印向 `alertmanager:9093` 推送失败的错误（`context deadline exceeded` / `no such host` 一类），属预期噪音，不影响抓取与规则评估。

### 3.3 `company-rag-grafana` —— 可视化看板

| 项 | 值 |
| --- | --- |
| 镜像 | `grafana/grafana:11.1.0` |
| 端口 | 宿主 `3000` → 容器 `3000` |
| 挂载 | 卷 `grafanadata:/var/lib/grafana` |
| 管理员口令 | 取 `.env` 的 `GRAFANA_ADMIN_PASSWORD`（`${...:?}` 强制必填，无默认值） |
| 重启策略 | **未声明**（即 `no`，见下文风险提示） |

**实测现状（重要）**：本仓库**没有任何 Grafana 配置落盘** ——

- 没有 `provisioning/datasources/`，即 Prometheus 数据源要在 UI 里手工添加；
- 没有 `provisioning/dashboards/` 或任何 dashboard JSON（全仓 `find` 无看板定义文件）；
- 当前实例内实测数据源列表与看板列表**均为空数组**。

也就是说：**现在启动 Grafana，登录后是一个空白实例**。它当前提供的实际价值 = 0，需要人工建数据源 + 建/导入看板之后才产生价值。这一现状在 `docs/deployment/document-pipeline-metrics-gray-release.md` 里也已被显式登记为「没有可提交的落点」。

#### 不启动的影响

- **业务侧**：零影响。
- **运维侧**：零功能损失（因为本来就没有看板）。看指标改用：
  - `curl http://localhost:9081/actuator/prometheus` —— 看 app 原始指标；
  - `http://localhost:9090` Prometheus UI 直接写 PromQL —— 功能上完全覆盖看板，只是没有排版。
- 它是三个容器里**唯一可以长期不启动而不损失任何现有能力**的。

---

## 四、决策建议：什么场景起哪些

| 场景 | 建议启动 | 理由 |
| --- | --- | --- |
| 本机临时改代码、只验证接口 | 仅 `app` | 三个旁路对功能零贡献，省 ~100MB 内存与磁盘增长 |
| 灰度发布 / 压测 / 需要观察指标 | `app` + `prometheus` | 需要指标落盘与趋势，暂不需要通知 |
| 长时间运行的演示 / 准生产 | `app` + `prometheus` + `alertmanager` | 出问题要能自动通知到人 |
| 需要给人演示监控大盘、做容量汇报 | 全部四个 | 只有这种场景 Grafana 有实际价值 |

只起 app 的写法（其余容器保持停止，配置与数据都不动）：

```bash
docker compose up -d app
```

后续补起其余服务，compose 会自动只创建缺失的那几个：

```bash
docker compose up -d prometheus alertmanager grafana
```

---

## 五、风险提示（不启动 vs 启动各自的代价）

1. **监控不自监控（不启动 Prometheus 的代价）**：`CompanyRagInstanceDown` 靠 Prometheus 自己评估，它停了就没人能报「app 宕机」。若接受不启动 Prometheus，必须另配存活探测。
2. **静默失效优先于功能失效**：`prometheus` / `alertmanager` 任一停摆，故障表现是「一切看起来正常」，而不是报错。这类问题排查成本远高于业务 Bug，建议至少把 `prometheus` 常驻。
3. **Grafana 重启策略曾不一致（已修复，2026-12-02）**：`app` / `prometheus` / `alertmanager` 都声明了 `restart: unless-stopped`，唯独 `grafana` 漏了。该缺口被一次真实的宿主机重启命中：其余三者自动拉起，Grafana 停在 `Exited (255)`，需手工 `docker compose up -d grafana` 才恢复。现已给 `docker-compose.yml` 的 grafana 服务补上 `restart: unless-stopped`，实测 `docker inspect` 显示 `restart=unless-stopped`、`/api/health` = 200。在此之前它确实是「启动的代价之一」——若你的环境用的是修复前的 compose 文件，宿主机重启后仍需手工拉起。
4. **`promdata` 卷会持续增长**：15s 抓取间隔 + 默认 15 天保留，长期运行需关注磁盘。卷独立于容器，`docker compose down`（**不带 `-v`**）不会删除它 —— 这也是本文档强调的重建姿势。
5. **Grafana 口令来源变更**：历史上该容器曾被手工 `docker run` 起过（口令硬编码在命令行、`restart=no`、不受 compose 托管）。由 compose 统一起动后，口令改读 `.env` 的 `GRAFANA_ADMIN_PASSWORD`，两处若不一致会以 `.env` 为准，登录不上时先核对这一点。
6. **`postgres` / `redis` 服务默认不启动是有意设计**：它们挂在 `profiles: ["stack"]` 下，本机复用了外部项目的 `pgvector-1` / `redis-1`（走 `external: docker_default` 网络）。**不要**为了「补齐服务」去执行 `docker compose --profile stack up -d`，会与既有实例抢 5432 / 6379 端口。

---

## 六、实测取证（2026-12-01）

| 检查项 | 命令 | 结果 |
| --- | --- | --- |
| 四容器状态 | `docker compose ps -a` | 全部 Up，`app` 为 `Up (healthy)` |
| 规则组已加载 | `GET :9090/api/v1/rules` | `company-rag-{availability,performance,capacity,tool-approval,document-pipeline}` 共 5 组 |
| 告警条数 | 同上 | 15 条 |
| 抓取目标健康 | `GET :9090/api/v1/targets` | `application="company-rag"` → `health: up` |
| Alertmanager 就绪 | `GET :9093/-/ready` | `OK` |
| SMTP 配置已渲染 | `GET :9093/api/v2/status` | `smtp_from` / `auth_username` 为真实地址，口令显示为 `<secret>`（证明模板渲染生效且凭据未泄漏明文） |
| 当前活跃告警 | `GET :9093/api/v2/alerts` | 1 条：`CompanyRagNoTraffic`（本机无流量，属预期） |
| Grafana 存活 | `GET :3000/api/health` | `200` |
| Grafana 数据源 | `GET :3000/api/datasources` | `[]`（空） |
| Grafana 看板 | `GET :3000/api/search?type=dash-db` | `[]`（空） |
| app 健康 | `GET :19081/actuator/health` | `{"status":"UP"}` |

---

## 七、相关文件索引

| 文件 | 内容 |
| --- | --- |
| `docker-compose.yml` | 四个服务的定义、端口、挂载、重启策略 |
| `prometheus.yml` | 抓取目标与规则文件挂载点 |
| `prometheus-rules.yml` | 15 条告警规则及每条的判据推导 |
| `alertmanager.yml` | 邮件通知模板（需渲染，不可直接挂载） |
| `alertmanager-entrypoint.sh` | 模板渲染逻辑 |
| `scripts/check-alert-metrics.sh` | 规则引用指标 vs 端点实际暴露的对账门禁（不依赖 Prometheus） |
| `docs/deployment/docker-deployment-guide.md` | 镜像构建与 Compose 部署主流程 |
| `docs/deployment/document-pipeline-metrics-gray-release.md` | 文档管道指标灰度观察口径 |
