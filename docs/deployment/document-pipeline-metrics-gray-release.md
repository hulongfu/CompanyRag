# 文档入库主链路指标 —— 灰度与观察清单

设计：`docs/superpowers/specs/2026-11-29-document-pipeline-step-metrics-design.md`（含 §十一 本地在线验证记录）
实施计划：`docs/superpowers/plans/2026-11-29-document-pipeline-step-metrics.md`

本清单只覆盖「新增两个指标 + 一条告警」这一件事。改动是**纯观测**的：`DocumentPipelineMetrics`
只记录、不参与任何业务判定，`PipelineStepExecutorTemplate` 的埋点全部在既有分支上旁路 `record`
后原样 `throw`。因此没有功能开关，**回滚 = revert 该提交**，不需要数据迁移。

---

## 1. 上线前必须跑的两条命令

两条都在本地跑过并通过（见 spec §十一），换环境后需重跑，因为它们校验的是**部署形态**而非代码。

```bash
# 1.1 规则语法（借 prometheus 镜像里的 promtool，无需本地安装）
docker run --rm -v "$PWD:/workspace:ro" -w /workspace \
  --entrypoint promtool prom/prometheus:v2.53.1 check rules prometheus-rules.yml
# 期望：SUCCESS: 15 rules found，exit 0
```

```bash
# 1.2 指标名与标签选择器对账（需实例已启动，管理端口 9081）
bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
# 期望：exit 0，输出含「3 个已校验 / 1 个跳过（非等值匹配）」
```

1.2 是唯一能拦住「告警静默永久失效」的一道闸：`promtool` 对「规则引用的指标名根本不存在」
一律给 SUCCESS（`scripts/check-alert-metrics.sh:8-14` 记录了本仓踩过的这个坑）。

- exit 3 → 家族名与规则引用不一致（改名事故）
- exit 4 → **预注册没生效**，`{outcome="failed"}` 在端点上匹配不到样本 ⇒ 该告警永远不会触发
- 「1 个跳过」是分母 `outcome=~"success|failed"`，脚本对正则选择器显式 SKIP，属预期，不是漏检

抓取端点若返回 401：`SecurityConfig:145-149` 的免鉴权按 `request.getLocalPort()==managementPort`
判定，只放行管理端口上的 `/actuator/prometheus`。Prometheus 侧必须配
`metrics_path: /actuator/prometheus`，落到默认 `/metrics` 会命中 `authenticated()`。

---

## 2. 生产环境仍需确认的两件事

本地验证覆盖不到的部分，只有这两条，逐条打勾后再进观察窗口。

- [ ] **`rag_` 前缀序列在真实数据源里可见**。本地是用 `curl` 直连端点确认的，生产要确认
  Prometheus 抓取 job 真的抓到了 `rag_document_pipeline_step_duration_seconds_count`
  （`http://<prom>/api/v1/series?match[]=rag_document_pipeline_step_duration_seconds_count`
  应返回 8 条 `{step,outcome}` 组合）。抓不到通常是 401 或 `metrics_path` 写错，
  此时规则加载正常、`health: ok`、但永不触发 —— 属于最难发现的一类失效。
- [ ] **看板与 runbook 把 `rag_document_pipeline_tasks_total` 标注为「管道执行次数」**。
  它含补偿与自愈重放，同一篇文档可能计多次，**不是文档篇数**，两者已知不可对账。
  按「文档处理量」标注会得出错误容量结论。
  > 载体说明：本仓库**没有** Grafana dashboard JSON（`find` 全仓无看板定义文件；
  > `docker-compose.yml:140-149` 的 grafana 服务只挂载 `grafanadata:/var/lib/grafana`，
  > 没有 dashboard provisioning 目录，看板全靠 UI 里手建或导入社区模板）。
  > 因此本项只能在部署环境的 Grafana UI 内手工完成，**没有可提交的落点**，
  > 也不要以「仓库里没有看板文件」为由判定此项不适用。若后续决定把看板纳入版本控制，
  > 需在有真实 Grafana 可导入验证的前提下再建，不要提交未经导入验证的 JSON。

---

## 3. 观察窗口看什么

| 指标 | 含义 | 健康 | 异常 → 处置 |
| --- | --- | --- | --- |
| `rag_document_pipeline_step_duration_seconds_count{step,outcome}` | 步骤终态次数（一次步骤只计一个样本，重试不重复计） | `outcome="success"` 为主 | `failed` 占比 > 0.5 且样本量 ≥ 10 → 触发 `CompanyRagDocumentPipelineFailing`（critical）。按 `step` 定位：`PARSE` 查 Tika 与文件可读性，`CHUNK` 查切分策略，`INGEST` 查 `doc_chunk` 落库，`VECTORIZE` 查 Embedding 供应商（另有 `CompanyRagEmbeddingCircuitOpen`） |
| `rag_document_pipeline_step_duration_seconds_{sum,max}{step,outcome}` | 整轮重试的总耗时，**不含 `pushState` 状态落库耗时** | 与改造前人工观察量级一致 | 只有 `_sum` 无 `_count` 增长 → 有步骤在超时前被进程杀掉，属另一类问题 |
| `rag_document_pipeline_tasks_total{outcome}` | 管道执行终态次数（含补偿/自愈重放） | `success` 为主，`aborted` 偶发 | `aborted` 持续增长 → 删除竞态变多（用户在解析过程中批量删文档），本身不是故障，但会稀释吞吐曲线；`failed` 与步骤级 `failed` 不同向 → 失败发生在步骤之外（`markPublished` 等），查 `文档管道任务失败` 日志 |

标签只有 `step` / `outcome`（`outcome` 取值固定为 `success` / `failed` / `aborted`）。
**严禁新增 `tenant` / `schema` 标签**：基数随租户线性膨胀，且指标端点会成为租户元数据泄露面。

`aborted` 专指 `PipelineNotFoundAfterDelete` 删除竞态，**刻意不计入告警的分子与分母**
（批量删除会稀释失败率造成系统性漏报）。改这条表达式前先读 spec §2.3 与 §5.2。

---

## 4. 回滚

指标与告警不改变任何业务行为，回滚即 revert 实现提交并重载规则：

```bash
promtool check rules prometheus-rules.yml   # 回滚后的规则文件仍需通过
```

回滚不影响已入库数据。唯一副作用是重新失去步骤级可见性 —— 回滚前确认不是想借它定位问题。
