# 上线就绪加固设计（Production Deploy Hardening）v1.3

> 日期：2026-10-07
> 类型：设计方案（Design Spec）
> 状态：**已批准**（五段设计逐段批准；四项裁决已按助手推荐定案，见 §0.2）
> 范围：修复「本地能跑」与「部署出去不会出事」之间的断链 —— 环境变量契约漂移、prod 弱配置无声启动、告警链从抓取第一步即失效、`docker build` / `docker compose up` 无法一键起。**不新增业务功能，不改动 RAG/Agent 主链路逻辑。**
> 定位前提（用户确认）：本项目下一步**准备真实上线**，且要求 **docker-compose 与 k8s 两套部署形态都能一键起，共用同一份环境变量契约**。

---

## 0. 前置结论与裁决记录

### 0.1 现状定性

主链路代码质量高：全仓 `src/main` + `src/test` 检索 `TODO|FIXME|XXX|HACK|UnsupportedOperationException|@Disabled|@Ignore` 仅命中 2 处历史注释（`company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/MultiRetrieveIntegrationIT.java:18`、`company-rag-rag/src/test/java/com/company/rag/rag/retriever/MultiRetrieveIntegrationTest.java:5`），唯一降级放行痕迹为 `company-rag-rag/.../SqlSchemaValidator.java:58`。**缺口不在业务代码，全部集中在部署与可观测性配置层。**

### 0.2 已定案裁决（均按助手推荐）

| # | 议题 | 裁决 |
|---|---|---|
| D1 | 弱配置防护方式 | 只做**统一启动校验器**（prod fail-fast，dev/test 豁免）。不引入 preflight 强度校验（`preflight.sh` 只管必需项存在性，强度判定全部归校验器，见 §1.2）；不采用「删除 yml 默认值以强制注入」策略（会打断本机开发）。§2.3 清空 Redis 明文默认值属泄露止血，不是该策略 |
| D2 | 范围 | 方案二：可上线 + 契约单一来源 + 告警/变量自检脚本。租户隔离回归网进 CI **不在本次范围**（登记为 §7 后续阶段） |
| D3 | 指标抓取鉴权 | 拆管理端口 `9081`（方案 B），前提是**不对宿主机发布该端口**；连带把全部健康探针从 8080 迁到 9081（§3.2.1），且实现前须先实测 4 个状态码（§6 第 3 项） |
| D4 | 镜像构建 | 改**多阶段构建**，使干净 clone 可 `docker compose up --build` 一键起；接受首次构建变慢 |
| D5 | DB 用户 | 统一为 `company_rag_app`；本机 5433 PG 由用户手动执行 §6.1 一次性 SQL |
| D6 | 端口 | 保持本机 **5433**（本机 5432 的 PG 无 vector 扩展，不可用） |
| D7 | `.env.docker.example` | **废弃**，compose 直接消费根目录 `.env` |
| D8 | 已泄露凭据（镜像仓库口令 / Redis 口令） | 镜像仓库口令已在公开仓库历史约 2 个月，**本次仅登记不处置**（见 §2.4）；Redis 口令清空 yml 默认值止血 |
| D9 | RLS 回归网位置 | **不进 CI**（Gitee Go 无 service container 用法证据，见 §5 P0 前置调研）；改为把 `scripts/run-it.sh` 修成可信关卡（§4.7）并作为 §6 第 5 项验收 |

### 0.3 一处对早期判断的更正（重要）

初判「`prometheus-rules.yml` 引用的指标名一个都不存在」**不成立**。Micrometer Prometheus 命名约定会把点号转下划线、给 Counter 追加 `_total`，故 `rag.requests.total` → `rag_requests_total`、`rag.cache.hits` → `rag_cache_hits_total` 均为**正确**引用。真实失效项见 §3，范围显著小于初判。

**v1.1 外部评审纠正的两处设计缺陷（已并入正文，此处留痕）**

1. **§3.2 初稿只把 `management.server.port` 当作"给 Prometheus 多开口子"，漏掉二阶影响**：该属性使全部 actuator 端点（含 liveness/readiness 探针）迁至 9081，三处现存健康检查（`k8s/deployment.yaml:78,87`、`docker-compose.yml:47`、`Dockerfile:99`）会同时失效 → k8s Pod 反复重启、compose 容器 unhealthy。已补 §3.2.1。
2. **§4.6 初稿「挂载整个 `./sql` 到 initdb.d」会导致初始化直接失败**：目录内 `fix_set_tenant_id_function.sql` 与 `hybrid-search-schema-migration.sql` 按字母序先于 `init.sql` 执行、表不存在、entrypoint 以 `ON_ERROR_STOP` 中止。已改为逐个文件挂载（§4.6.1）。

**v1.2 第二轮评审纠正（已并入正文，此处留痕）**

3. **§4.3 引入 `COPY . .` 却断言"`.dockerignore` 保持不变"——自相矛盾**：`.dockerignore` 无任何 `.env` 条目，而 `.gitignore` 对 Docker 构建无效；本机 `.env`（2643 B）与 `company-rag-bootstrap/.env.docker`（1081 B）均含明文口令。真实风险面为构建上下文 + builder 层缓存（多阶段使最终镜像暂不含密钥），但为后续改动留下地雷。已补屏蔽条目与 §6 第 9 项。附带纠正：`.dockerignore:12` 的 `target/` **不匹配**各模块 `target/`（需 `**/target/`），初稿"已核实不会带入产物"为不实断言。
4. **§1.2 声称与 §2.2"判定口径完全一致"为伪**：两处规则实际不等价（`<` 只在 shell 侧；`POSTGRES_PASSWORD` 只有字面黑名单）。已抽出唯一 `isPlaceholder` 定义（§2.2），删除该断言，并加 §6 第 8 项交叉一致性验证。
5. **`APP_DB_PASSWORD` 与容器内超管 `POSTGRES_PASSWORD` 同 token 两义**，易被误接成"应用口令 = 超管口令"，破坏 §1.3 的最小权限意图。已改名 `RAG_DB_PASSWORD` 脱离 `POSTGRES_*` 命名空间，并写出完整取值链（§4.6）。
6. **新发现（实测，非评审提出）：裸 `envsubst` 会静默截断 admin 的 bcrypt 哈希**（`$2a$10$…` → `$2a$10`），导致 admin 永久无法登录且无任何报错。已强制白名单形式 `envsubst '${RAG_DB_PASSWORD}'` 并加 §6 第 10 项。

**v1.3 第三轮评审纠正（已并入正文，此处留痕）**

7. **§2.2 与 §1.2 的占位符标记集合仍不等价，且分裂落在真实默认值上**：`default_dashscope_api_key` / `default_siliconflow_api_key` 是 `application-prod.yml:22/31/37` 的 yml 内联默认值（用户不填即生效），而 §1.2 的 preflight 标记集缺 `default_` → 预检放行、直到调 LLM 才 401。已把标记集合抽为 `PLACEHOLDER_MARKERS` 唯一定义（§2.2），两边逐字相同，并把规则应用到**全部**凭据变量；§6 第 8 项改为同样本双向断言，样本含 `default_` 哨兵。
8. **§4.6.1 证据失实**：`init.sql;D` 已被用户删除（原列于目录清单）；`migrate_vector_store_to_uuid.sql` 字母序在 `init.sql` **之后**（`m` > `i`，实测排序），原"三个迁移脚本先执行"及 §0.3 原"5 个迁移/种子 SQL"均失实 —— 实际先于 `init.sql` 的只有 2 个。已按实测排序重写清单（结论"初始化中止"不变）。
9. **行号订正**：`GRAFANA_ADMIN_PASSWORD` 的 `${VAR:?}` 在 `docker-compose.yml:95`（`:99` 是顶层 `volumes:`）；`.env.docker.example` 的 `POSTGRES_USER=postgres` 在 `:22`（`:20` 是 `POSTGRES_PORT=5432`）。
10. **§6 第 5 项硬编码旧容器名**，与 §4.7 已对齐的新默认值矛盾，新人照抄会连不上 → 改为默认照抄、仅旧容器场景才覆盖，并说明误加覆盖会被 `--strict` 判失败。

---

## 1. 环境变量契约：按「拓扑 / 凭据」二分

### 1.1 问题事实

同一个「数据库用户」在 6 处取值互不相同：

| 位置 | DB 用户 | DB 端口 |
|---|---|---|
| `company-rag-bootstrap/src/main/resources/application.yml:36-37` | `company_rag_app` / 口令默认 `company_rag_app123456` | 5433 |
| `application-prod.yml:3` | — | 5432 |
| `.env.example:14` | `company_rag_user` | 5433 |
| `company-rag-bootstrap/.env.docker.example:22` | `postgres` | 5432（`:20`） |
| `docker-compose.yml:9` | `company_rag_user`（容器超管语义） | — |
| `sql/init.sql:21` | 仅创建 `company_rag_app` | — |

后果：按 `.env.example` 起 compose，应用会以 `company_rag_user` 连接一个**只存在 `company_rag_app`** 的库 → 认证失败。

**根因 A（语义冲突）**：`POSTGRES_USER` 一名两义 —— `docker-compose.yml:9` 用它作 **PostgreSQL 容器超级用户**（官方镜像语义），`application.yml:36` 用它作**应用连接用户**（最小权限、受 RLS 约束）。二者**必须不同值**：若应用用户即超管，`init.sql:155-160` 的 `FORCE ROW LEVEL SECURITY` 对超管不生效，租户隔离静默失效。k8s 侧已分开（`k8s/postgres.yaml:41` 用 `postgres`，`k8s/secret.yaml` 另有 `POSTGRES_SUPERUSER_PASSWORD`），仅 compose 侧混用。

**根因 B（dev profile 绕过契约）**：`application-dev.yml:3` 硬编码 `jdbc:postgresql://localhost:5433/company_rag`，**未使用占位符** —— dev profile 下 `.env` 的 `POSTGRES_HOST/PORT/DB/USER` 四项全部失效，改 `.env` 不生效。契约要成立，此行必须改为占位符形式。

修法（口径明确，避免实现时二次决策）：改为与 `application.yml:35` 完全同构的形式

```yaml
url: jdbc:postgresql://${POSTGRES_HOST:localhost}:${POSTGRES_PORT:5433}/${POSTGRES_DB:company_rag}
```

保留 `5433` 作默认值（D6：本机 5432 的 PG 无 vector 扩展），使 `.env` 缺失时本机仍能起。注意 `application.yml:35` 的默认端口同为 5433，而 `application-prod.yml:3` 为 5432 —— 二者不矛盾（前者本机、后者容器内），保持现状不改，仅在 §1.2 的注释约定里说明。

### 1.2 设计：变量分两类，各有唯一来源

| 类别 | 变量 | 唯一来源 | 理由 |
|---|---|---|---|
| **拓扑类**（随部署位置变化） | `POSTGRES_HOST`、`POSTGRES_PORT`、`REDIS_HOST`、`REDIS_PORT` | 部署清单：compose 的 `environment:` 写死 `postgres`/`5432`/`redis`/`6379`；k8s ConfigMap 同值；**本机 dev 由 `.env` 提供** | 同一镜像需跑在本机 dev / compose 内网 / k8s 集群内三种网络位置。`POSTGRES_PORT` 会被拼进 JDBC URL，容器内填 5433 必然连不上（pgvector 镜像内部固定监听 5432），故它**不可能**由一份共享 `.env` 同时满足三种拓扑 |
| **凭据 / 开关类**（与部署位置无关） | `DASHSCOPE_API_KEY`、`SILICONFLOW_API_KEY`、`JWT_SECRET`、`POSTGRES_USER`、`POSTGRES_PASSWORD`、`POSTGRES_SUPERUSER`、`POSTGRES_SUPERUSER_PASSWORD`、`REDIS_PASSWORD`、`GRAFANA_ADMIN_PASSWORD`、SMTP 四项、各业务开关与路径 | `.env`（唯一契约源，由 `.env.example` 定义 key 集合） | 与网络位置无关，一份即可 |

配套约定：

- `.env.example` 保留拓扑类变量但逐条注明「仅本机开发用；容器/k8s 由部署清单覆盖，勿依赖此值」。
- `scripts/preflight.sh` **只校验凭据/开关类**必需项非空；必需 key 列表**从 `.env.example` 解析得出**（约定：值不得为空，且不得命中 §2.2 定义的 `PLACEHOLDER_MARKERS` —— contains `your-` / `your_` / `<` / `default_`，startswith `sk-your-`；用 contains 而非 startswith，否则 `your_dashscope_api_key_here` 这类下划线形式会被放行），脚本内不重复硬编码清单，避免两处漂移。**标记集合以 §2.2 为唯一定义源，两边必须逐字相同**（shell 与 Java 无法共享代码，故靠 §6 第 8 项的同样本双向断言守住，不靠"反正一致"的声明）。
- k8s Secret/ConfigMap 的 key 名与 `.env` 完全同名（现已部分同名，本次补齐 `REDIS_PASSWORD`、`GRAFANA_ADMIN_PASSWORD`）。

**`.env.example` 的具体改动清单（不可遗漏，否则 §6 第 4 项「一键起」直接失败）**

| 行 | 现值 | 改为 | 原因 |
|---|---|---|---|
| `:14` | `POSTGRES_USER=company_rag_user` | `POSTGRES_USER=company_rag_app` | §1.1 根因 A 的直接后果：不改则用户按 example 拷 `.env` 后，应用以 `company_rag_user` 连一个只存在 `company_rag_app` 的库 → 认证失败。D5 的裁决必须落到这一行才算生效 |
| 新增 | — | `POSTGRES_SUPERUSER_PASSWORD=<部署时填写>` | §4.2 的 compose 用 `${VAR:?}` 强制必填；不写进 example 则干净 clone 直接 `docker compose up` 失败 |
| 新增（注释项） | — | `# POSTGRES_SUPERUSER=postgres`（注明"非机密，compose 已有默认值，仅命名不同时需要"） | 该值恒为 `postgres` 且非机密，用 `:?` 强制填写无收益，反而增加一键起摩擦 |

### 1.3 变量改名与拆分

```
POSTGRES_SUPERUSER / POSTGRES_SUPERUSER_PASSWORD   → 仅 postgres 容器初始化消费（compose / k8s），应用不读，值 = postgres
POSTGRES_USER / POSTGRES_PASSWORD                  → 仅应用连接消费（application.yml），值 = company_rag_app
```

`docker-compose.yml:9-10` 相应改为：

```yaml
POSTGRES_USER: ${POSTGRES_SUPERUSER:-postgres}              # 非机密，给默认值以免阻塞一键起
POSTGRES_PASSWORD: ${POSTGRES_SUPERUSER_PASSWORD:?POSTGRES_SUPERUSER_PASSWORD is required}
```

⚠️ 只有**机密项**用 `${VAR:?}` 强制；非机密的 `POSTGRES_SUPERUSER` 用 `:-` 默认值。若对它也用 `:?`，干净 `.env`（该键按上文设计为可选注释项）下 `docker compose up` 会因必填缺失直接失败。

### 1.4 `.env.docker.example` 废弃

两个文件需分别处置（名称相近但状态完全不同，勿混淆）：

| 文件 | 状态 | 处置 |
|---|---|---|
| `company-rag-bootstrap/.env.docker` | **未跟踪**，被 `.gitignore:25` 忽略，仅存在于本机 | 由 `Dockerfile:52` 的 `COPY company-rag-bootstrap/.env.docker /app/.env` 引用 → 干净 clone 无此文件，**构建必失败**。删除该 COPY 行（§4.3） |
| `company-rag-bootstrap/.env.docker.example` | **已被 git 跟踪**（`git ls-files` 命中），值为 `postgres` 超管 + `docker-pgvector-1`，违反最小权限且 RLS 对超管无效 | 删除该文件；compose 与 k8s 统一消费根目录 `.env` |

---

## 2. prod fail-fast 启动校验器

### 2.1 现状（实读 `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/CompanyRagApplication.java:57-105`）

| 变量 | 当前行为 | prod 下后果 |
|---|---|---|
| `JWT_SECRET` | prod 下缺失或等于某固定串 → 抛异常（`:63-74`）✅ | 黑名单仅 1 个串，`changeme` 可通过；长度/Base64 校验另存于 `JwtSecurityValidator`，两处重复 |
| `POSTGRES_PASSWORD` | **仅 warn**（`:81-91`） | prod 以默认口令 `company_rag_app123456` 起服务 |
| `DASHSCOPE_API_KEY` | **仅 warn**（`:94-103`） | 以 `default_dashscope_api_key` 一路跑到调 LLM 才 401 |
| `SILICONFLOW_API_KEY` | **完全不检查** | embedding 首次入库才炸 |
| `REDIS_PASSWORD` | **完全不检查** | 叠加 §4.2 根因 ⑤ 直接连不上 |

### 2.2 设计

新增 `company-rag-common/src/main/java/com/company/rag/common/config/ProductionConfigValidator.java`（与 `JwtSecurityValidator` 同包），由 `CompanyRagApplication.main()` 在 `SpringApplication.run` **之前**调用（保持现有 fail-fast 时机，可覆盖 `java -jar` 路径），替换现有 `validateProductionEnvironment()` 内联逻辑。

**先定义唯一的占位符判定口径（`isPlaceholder`）** —— 所有凭据变量共用同一函数、同一标记集合，不做变量特化：

```
占位符标记集合 PLACEHOLDER_MARKERS（两个实现必须逐字相同）
  contains 类：your-   your_   <   default_
  startswith 类：sk-your-
判定：值为空 → 占位符
      或 值命中上述任一标记 → 占位符
```

四个标记各自堵住一条**真实存在**的漏过路径（全部实测核证，非假设）：

| 标记 | 堵住的真实值 | 该值所在处 |
|---|---|---|
| `your_`（contains） | `your_dashscope_api_key_here` | `CompanyRagApplication.java:96` 现有哨兵串（**不以** `sk-your-` 开头，仅前缀判定会放行） |
| `sk-your-`（startswith） | `sk-your-dashscope-api-key` | `.env.example:5/8` 的示例值 |
| `default_`（contains） | `default_dashscope_api_key`、`default_siliconflow_api_key` | `application-prod.yml:22/31/37` 的 yml 内联默认值 —— **真实在跑的哨兵**：用户 `.env` 不填该项时，Spring 就用这个值。preflight 若无此标记会放行，直到调 LLM 才 401 |
| `<`（contains） | `<your-base64-encoded-jwt-secret-here>` 等 | `.env.example` 自身的尖括号占位写法。不拦则以**字面量**通过校验、连库/签发 JWT 失败，把"配置没填"伪装成"运行期故障" |

⚠️ `default_` 用 **contains 而非 startswith**：哨兵值 `default_dashscope_api_key` 本身以 `default_` 开头，两种都行；但 contains 能额外覆盖 `rag_default_xxx` 这类前缀变体，且不增加误报风险（真实密钥不会恰好含 `default_`）。

**两个实现共享同一份定义的机制**：Java 与 shell 无法共享代码，故以**本小节为唯一定义源**；`ProductionConfigValidator` 内以 `private static final` 常量声明，`scripts/preflight.sh` 内以注释 `# 定义源：docs/superpowers/specs/2026-10-07-...-design.md §2.2` 指回此处，且 §6 第 8 项用**同一组样本值双向断言**守住漂移（不靠"反正一致"的声明）。

⚠️ 规则必须**应用到全部凭据变量**（`DASHSCOPE_API_KEY`、`SILICONFLOW_API_KEY`、`JWT_SECRET`、`POSTGRES_PASSWORD`、`REDIS_PASSWORD`），不得只对 API Key 生效 —— 否则 §1.2 的 preflight 与校验器会在 `POSTGRES_PASSWORD` 上口径分裂（preflight 拦得住尖括号占位、validator 放行），用户仍会撞上"过了预检却在运行期失败"。

| 变量 | prod 必需 | 判定规则 |
|---|---|---|
| `DASHSCOPE_API_KEY` / `SILICONFLOW_API_KEY` | 是 | `!isPlaceholder(v)` |
| `JWT_SECRET` | 是 | `!isPlaceholder(v)`，再沿用 `JwtSecurityValidator` 的 Base64 + 解码后 ≥32 字节 + 黑名单（黑名单补 `changeme`） |
| `POSTGRES_PASSWORD` | 是 | `!isPlaceholder(v)`，且 ∉ 弱口令黑名单 {`company_rag_app123456`, `changeme`} |
| `REDIS_PASSWORD` | 是 | `!isPlaceholder(v)`（依据 §4.2 根因 ⑤：Redis 服务端将强制 requirepass） |
| `GRAFANA_ADMIN_PASSWORD` | 否 | 由 compose `${VAR:?}` 拦截（`docker-compose.yml:95` 已是此形态），不重复 |

⚠️ 注意 `POSTGRES_PASSWORD` 的旧写法是"仅字面黑名单"，黑名单里塞 `your_strong_database_password_here` 只能命中这一个串，换个占位写法（尖括号、`your_db_pwd` 等）就漏过。改为**先过统一的 `isPlaceholder`，再过弱口令黑名单**，两类判定各管各的语义。

判定口径：

- **调用形态**：`ProductionConfigValidator` 提供静态入口 `validate(String activeProfile, Function<String,String> envLookup)`，由 `main()` 直接调用（不注册为 Spring Bean）。理由：需在 `SpringApplication.run` 之前执行，此时容器尚不存在。依赖方向合规 —— `company-rag-bootstrap` 依赖 `company-rag-common`（铁律 R1 允许的方向）。
- 仅当 active profile 含 `prod` 时启用（复用现有 `resolveActiveProfile()`，`CompanyRagApplication.java:115-122`）；dev / test / 无 profile 全部跳过，本地开发与单测不受影响。
- 失败时抛 `IllegalStateException`，消息包含变量名 + 生成方法提示，**不得打印变量值**（仅可打印掩码，沿用 `JwtSecurityValidator.maskKey` 思路）。
- 黑名单常量抽到单一位置（`ProductionConfigValidator` 内定义，`JwtSecurityValidator` 引用），消除现有两处重复。
- `JwtSecurityValidator` **保留**：它校验的是 `JwtProperties` 绑定后的值，覆盖「绕过 `main()` 直接跑测试切片 / 其他启动入口」的场景，两者互补不冲突。

### 2.3 顺带修复：仓库明文口令（根因 ⑥）

`application-dev.yml:60` 与 `application-test.yml:44` 形如 `${REDIS_PASSWORD:<真实口令>}`，两个文件均被 git 跟踪（行长 59 字符，已核实含明文口令）。这违反项目 iron-rules「敏感信息通过环境变量注入」。

改法：默认值清空为 `${REDIS_PASSWORD:}`，真实口令只留 `.env`。

⚠️ **风险（必须声明）**：此项属**已入库的历史凭据**。清空默认值只止血，不撤销泄露。是否轮换该 Redis 口令由用户决定；彻底清除 git 历史需 `git filter-repo` + 强制推送，影响所有协作者，**本设计不将其纳入实施范围**。

### 2.4 已泄露凭据登记（本次仅记录，不处置）

| 凭据 | 位置 | 泄露范围 | 状态 |
|---|---|---|---|
| 镜像仓库账号口令（`registry.gitee.com`，用户名 `LongHuDaoChang`） | `.workflow/流水线 -202607241741.yml`（`password:` 字段为明文真实值，引入于 `b81330f` / `6174ea3`，2026-07-26） | **公开**：该文件已存在于 `origin/main`（github.com/hulongfu/CompanyRag 公开仓库）与 `gitee` 远端，公开约 2 个月 | 用户裁决：**暂不处理，仅登记** |
| Redis 口令（§2.3） | `application-dev.yml:60`、`application-test.yml:44` | 公开（同上两个远端） | 本次清空默认值止血；是否轮换待定 |

⚠️ **必须留档的判断**：镜像仓库口令已进公开历史，**轮换是唯一有效处置**；删除文件或改写 yml 均无法撤销已泄露的凭据。用户已知悉该结论并选择暂不处理，故本设计不改动 `.workflow/*.yml`。若后续决定处置，正确顺序是「先轮换 token → 再把 yml 明文改为 `${GITEE_USERNAME}` / `${GITEE_PASSWORD}`（与 `.gitee/workflows/ci.yml:47-48` 现有写法一致）」；`git filter-repo` + 双远端强推在轮换后收益趋近于零，不建议。

---

## 3. 可观测性告警链修复

### 3.1 五条根因（逐条实读核实）

| # | 根因 | 证据 |
|---|---|---|
| 0 | **Prometheus 当前根本抓不到数据**：`/actuator/prometheus` 要求认证，而抓取配置无任何 authorization | `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/config/SecurityConfig.java:117` 为 `.authenticated()`；`prometheus.yml:15-22` 无 `basic_config`/`authorization`。后果：每次抓取 401 → 自定义指标全缺 → `up{job="company-rag"} == 0` **恒成立** → `prometheus-rules.yml:14` 的 `CompanyRagInstanceDown` 在应用健康时持续误报，其余规则因无数据永不触发 |
| 1 | 两条 P95 告警引用的 `_bucket` 序列不存在 | `prometheus-rules.yml:39,50` 用 `rag_llm_duration_seconds_bucket` / `rag_request_total_seconds_bucket`；全仓检索 `publishPercentileHistogram` / `management.metrics.distribution` 命中 0，Micrometer 默认不导出桶 → `histogram_quantile` 恒空 |
| 2 | `CompanyRagNoTraffic` 逻辑错 | `prometheus-rules.yml:26` 的 `max_over_time(rag_requests_total[10m]) == 0` 作用在**累计型 Counter** 上，服务收到过 1 个请求后永久 >0，永不告警 |
| 3 | `CompanyRagCacheHitRateLow` 表达式不自洽 | `prometheus-rules.yml:74-75`：瞬时绝对值 `(misses+hits) > 0` 与 `rate()` 混在同一表达式比较 |
| 4 | 告警末端本来就空转 | `alertmanager.yml:5` 自述「当前【不实际发送告警邮件】」（163 SMTP 仅 PLAIN，Alertmanager 底层 Go `net/smtp` 只支持 LOGIN/CRAM-MD5） |

### 3.2 抓取鉴权：拆管理端口（D3）

`application.yml` 的 `management` 段（现 `:208-233`）新增：

```yaml
management:
  server:
    port: 9081
```

`SecurityConfig.java:117` 的 8080 侧鉴权规则**保持不变**（仍 `authenticated()`）。

- compose：app 服务用 `expose: ["9081"]` 而**非** `ports:`；`prometheus.yml:19` 的 target 改为 `app:9081`。
- k8s：`k8s/deployment.yaml` 增加 `containerPort: 9081`，**不为其建 Service、不对外暴露**；Prometheus 抓取走集群内网（Prometheus 本身的 k8s 清单不在本次范围，见 §7）。

#### 3.2.1 二阶影响：全部 `/actuator/**`（含健康探针）从 8080 迁到 9081（必须同步改，否则部署即挂）

`management.server.port` 一旦设置，Spring Boot 会创建**独立的 management Web 上下文**，所有 actuator 端点（**包括 `/actuator/health/liveness` 与 `/actuator/health/readiness`**）只在 9081 提供，**主服务 8080 不再暴露任何 actuator 端点**。这不是"给 Prometheus 多开一个口子"，而是把探针端点整体搬家。三处现存健康检查会同时失效：

| 位置 | 现状 | 拆分后 | 处置 |
|---|---|---|---|
| `k8s/deployment.yaml:77-78` | `livenessProbe` `path: /actuator/health/liveness` `port: 8080` | 探针失败 → Pod 反复重启 | path 不变，**`port` 改 9081** |
| `k8s/deployment.yaml:86-87` | `readinessProbe` `port: 8080` | 永不就绪 → Service 无 endpoint | **`port` 改 9081** |
| `docker-compose.yml:47` | `wget http://localhost:8080/actuator/health/liveness` | 容器标记 unhealthy，依赖它的服务受阻 | 改 `localhost:9081` |
| `Dockerfile:99` | `HEALTHCHECK CMD wget http://localhost:8080/actuator/health/liveness` | 镜像自带健康检查同样失效 | 改 `localhost:9081` |

- k8s 侧把探针指向 9081 **不会**造成对外暴露：kubelet 直接访问 Pod IP 上的端口，与是否建 Service 无关。这与"9081 不建 Service、不发布到宿主机"的约束不冲突。
- `application.yml:220-223` 的 `management.endpoint.health.probes.enabled: true` 无需改动，liveness/readiness 组随 management 端口一起搬家。

⚠️ **前提假设，必须先实测再继续实现**：management 子上下文有**自己独立的安全自动配置**（`ManagementWebSecurityAutoConfiguration`），不继承 `SecurityConfig` 的 8080 规则链。因此两侧行为均不可预设：

- 8080 侧 `/actuator/prometheus` 的返回码取决于「Security 过滤链是否先于 handler 映射生效」→ 可能是 401（matcher 命中、要求认证），也可能是 404（端点已不在主上下文）。**不预设具体码**，只要求「非 200」。
- 9081 侧 `/actuator/prometheus` 可能因 management 上下文的默认 basic auth 返回 401 → 那样 Prometheus 与探针会一起失效，D3 直接不可用。

故 §6 第 3 项的验收改为**实测记录 4 个状态码**（8080/9081 × `prometheus`/`health/liveness`），判据为「9081 的 prometheus 与 liveness 均 200，8080 的 prometheus 非 200」。若 9081 被 management 上下文的安全配置拦截，处置手段是在 `application.yml` 加 `spring.security.user` 相关配置或为该上下文显式放行（实现时按实测结果定），**退回方案 A**（`/actuator/prometheus` 改 `permitAll()` + 内网 IP 白名单）是最后兜底。

⚠️ **风险（必须声明）**：9081 免鉴权的安全前提是**绝不对宿主机发布该端口**。若误写 `ports: "9081:9081"`，等同于把 JVM/流量/连接池指标暴露公网。此项列为 code review 必查点。

#### 3.2.2 顺带清理：`management.security.enabled` 是死配置

`application.yml:232-233` 的 `management.security.enabled: true` 自 Spring Boot 2.x 起已被移除，3.4 下不会被任何 `@ConfigurationProperties` 绑定 —— 它是纯注释性文本，实际安全行为由 `SecurityConfig` 与 management 上下文的安全自动配置决定。本次删除这两行，避免后续读者误以为"已配置好端点鉴权"（与本设计要根治的「账面与现实相反」同源）。

### 3.3 规则表达式修复

- 根因 1：`application.yml` 的 `management.metrics.distribution` 段为 `rag.llm.duration` 与 `rag.request.total` 开启 `percentiles-histogram: true`（仅 yml，不改 Java），使 `_bucket` 序列真实存在。
- 根因 2：改为 `absent(rag_requests_total) or increase(rag_requests_total[10m]) == 0`。
- 根因 3：统一 `rate()` 口径，前置条件同改 rate 形式：
  ```
  sum(rate(rag_cache_misses_total[5m])) / (sum(rate(rag_cache_hits_total[5m])) + sum(rate(rag_cache_misses_total[5m]))) > 0.8
  ```
  分母为零时表达式结果为 NaN 不触发告警，符合「无流量不应报缓存命中率低」的预期语义。
- 根因 4：**本次不引入新告警渠道**（YAGNI）。只做两件事：① `alertmanager.yml` 顶部注释由「文档化占位」改为明确的「当前无有效通知渠道，告警仅在 Alertmanager UI 可见」；② 增加一个名为 `blackhole` 的显式空接收器并让 `route.receiver` 指向它，避免读者误以为邮件会发出。真实发信（换支持 LOGIN 的 SMTP 或接 webhook）单独立项。

### 3.4 指标名自检脚本

新增 `scripts/check-alert-metrics.sh`：从 `prometheus-rules.yml` 抽取所有 `rag_*` 指标引用，与 `curl -s <管理端口>/actuator/prometheus` 输出的 `# TYPE` 行集合比对；凡「规则引用但端点未暴露」则打印差异并以非零码退出。

**名称归一化规则（必须精确，否则脚本自身产生误报）**：把规则中的序列名归并到**家族名**后与 `# TYPE` 比对，剥离规则侧的 `_bucket` / `_count` / `_sum` / `_max` 后缀；**`_total` 不可剥离**。

- 剥 `_bucket`：规则 `rag_llm_duration_seconds_bucket`（`prometheus-rules.yml:39`）→ 家族 `rag_llm_duration_seconds`，与端点 `# TYPE rag_llm_duration_seconds summary`（开启 histogram 后为 histogram）匹配。若连 `_seconds` 一起剥成 `rag_llm_duration`，则永远匹配不上 → 恒报"指标缺失"，一个用来治假自信的脚本自己产生假阴性。
- **不剥 `_total`**：Counter `rag.requests.total` 在端点上暴露的 `# TYPE` 名**就是** `rag_requests_total`，剥掉会凭空制造差异。

作用：把「告警是活的」从口头承诺变成可执行断言 —— 这是本次踩坑（初判与真实失效项不一致）的根治手段。脚本对本地已启动的应用运行，不依赖 CI。

**必须先区分「抓取失败」与「指标缺失」**：脚本先取 HTTP 状态码，非 200 直接以「端点不可达 / 需鉴权」报错退出（否则 §3.1 根因 0 的 401 会被误判成"所有指标都不存在"，掩盖真实差异类型）。两类失败用不同退出码：2 = 抓取失败，3 = 存在未暴露的指标。

---

## 4. 部署链一键起

### 4.1 根因 5：`POSTGRES_USER` 语义冲突

见 §1.1 / §1.3，修复即解。

### 4.2 根因 ⑤：compose 的 Redis 无密码，应用却带密码去连

`docker-compose.yml:22-32` 的 redis 服务无 `requirepass`，而应用读 `REDIS_PASSWORD`（`application.yml:78`、`application-prod.yml:59`）。Redisson 向未设密码的服务端发 `AUTH` 会被直接拒绝（`ERR Client sent AUTH, but no password is set`）→ prod profile 下 compose 起来即崩。

改法：redis 服务加

```yaml
command: ["redis-server", "--requirepass", "${REDIS_PASSWORD:?REDIS_PASSWORD is required}"]
```

healthcheck 同步为 `redis-cli -a "$REDIS_PASSWORD" ping`。k8s 侧 `k8s/redis.yaml`（现无 `command`，见 `:19-24`）同步加 `--requirepass`，密码从 Secret 取。

### 4.3 根因 7：镜像构建不可复现

两个独立原因：

1. `Dockerfile:52` `COPY company-rag-bootstrap/.env.docker /app/.env`，而 `.gitignore:25` 正忽略 `.env.docker`（仓库只有 `.env.docker.example`）→ 干净 clone 必失败。随 §1.4 废弃该文件一并删除此 COPY。
2. `Dockerfile:42` `COPY company-rag-bootstrap/target/*.jar app.jar` 要求先手工 `mvn package`（Dockerfile 头部注释说明这是刻意选择：复用本地 Maven 缓存，构建 2-3 分钟）。这与「一键起」直接冲突。按 D4 改多阶段构建：

```dockerfile
# 阶段 1：构建
FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /build
COPY maven-settings.xml /root/.m2/settings.xml     # 复用仓库已有的阿里云镜像配置
COPY pom.xml .
COPY company-rag-common/pom.xml company-rag-common/
# ...（其余 7 个模块 pom.xml 同理，先只拷 pom 以最大化依赖层缓存）
RUN mvn -B -q dependency:go-offline
COPY . .
RUN mvn -B -q clean package -DskipTests

# 阶段 2：运行（现有 python3/pip 安装、非 root 用户、目录属主逻辑原样保留）
FROM docker.m.daocloud.io/library/eclipse-temurin:17-jre
WORKDIR /app
# ...（保留现 Dockerfile:15-40、55-94 的依赖安装与用户创建）
COPY --from=builder /build/company-rag-bootstrap/target/*.jar app.jar
COPY agent_skills /app/agent_skills
```

配套要点：

- ⚠️ **`.dockerignore` 必须先补密钥屏蔽条目，再引入 `COPY . .`（顺序不可颠倒）**。现 `.dockerignore` **一个 `.env` 相关条目都没有**（全文只有 `*.log`/`*.bak`/`*.tmp`/`*.swp` 等），而 `.gitignore:24-27` 忽略的 `.env` / `.env.docker` / `.env.local` **对 Docker 构建完全无效** —— Docker 只读 `.dockerignore`。本机实测两个文件都真实存在且含明文口令：根目录 `.env`（2643 B，含 DASHSCOPE / SILICONFLOW / JWT / POSTGRES / REDIS）、`company-rag-bootstrap/.env.docker`（1081 B）。`COPY . .` 会把它们送进**构建上下文与 builder 中间层**。
  - 精确界定风险（勿夸大，也勿轻视）：因 §4.3 是**多阶段**构建，runtime 阶段只 `COPY --from=builder` jar 与 `agent_skills`，**最终运行镜像层不含 `.env`**。真实暴露面是：① 明文密钥进入构建上下文并驻留本地/CI 的 BuildKit 层缓存，有 daemon 权限者可提取；② 这是**未来的地雷** —— 任何人把多阶段简化回单阶段，或误写 `COPY --from=builder /build /app`，密钥立即进入分发镜像。本设计主题为"凭据泄露止血"（§2.3/§2.4），不在这里留缺口。
  - 必须追加的条目（同时把 `target/` 的缺陷一并修掉，见下条）：

    ```
    # 密钥文件（Docker 不读 .gitignore，必须在此显式屏蔽）
    .env
    .env.*
    !.env.example
    **/.env
    **/.env.*
    !**/.env.example
    *.backup
    ```

    `.env.example` 是纯占位符、无泄密风险，保留在上下文中不影响构建；用 `!` 反向排除只是为了让"屏蔽是刻意选择"在文件里自解释。
- ⚠️ **`.dockerignore:12` 的 `target/` 只匹配上下文根级目录**，`company-rag-common/target/` 等**各模块产物并未被排除**（Docker 的 `.dockerignore` 遵循自身模式语法，跨层级需显式 `**/`）。故初稿"已含 `target/`、无需改动、不会把宿主机构建产物带入镜像层"**不成立**，应改为 `**/target/`。功能上因 builder 内 `mvn clean package` 会重新生成，脏产物不会进入 jar，但会无谓扩大上下文与 `COPY . .` 层的失效面。
- `.dockerignore` 现忽略 `docs/`、`*.md`（`!README.md` 除外）、`*.sh`、`Dockerfile`、`docker-compose.yml`，对构建无影响，保持不变。注意 `*.sh` 只影响镜像构建上下文，**不影响** §4.6.1 的 `sql/initdb/00-init.sh` —— 后者由 compose 以 volume 挂载进 postgres 容器，不经镜像。
- 采用 `dependency:go-offline` + 镜像层缓存这条更稳的路，**不引入 `RUN --mount=type=cache`**，以保持构建行为可预测（Docker 28.5.1 已就绪，BuildKit 默认开启，但 cache mount 会掩盖 `go-offline` 未收全依赖的问题）。
- 保留 `ENV SPRING_PROFILES_ACTIVE=prod`（现 `Dockerfile:89`）与 `ENV PYTHON_EXEC_PATH` / `SKILLS_PATH`（`:83,86`）；凭据全部由 compose `env_file` / k8s Secret 注入。
- 已知代价（用户接受）：首次构建需在容器内下载全部依赖，明显变慢。
- **`Dockerfile:99` 的 `HEALTHCHECK` 必须同步改为 `http://localhost:9081/actuator/health/liveness`**（§3.2.1）。漏改则镜像自带健康检查失效。

### 4.4 根因 6：compose 的 app 服务缺环境变量注入

`docker-compose.yml:34-40` 仅注入 3 个变量（`DASHSCOPE_API_KEY`、`SILICONFLOW_API_KEY`、`JWT_SECRET`），`POSTGRES_HOST/PORT/DB/USER`、`REDIS_HOST/PORT` 全靠 `application-prod.yml` 的 `localhost` 默认值 → 容器内连不上 postgres 服务。

按 §1.2 二分法改：

```yaml
  app:
    build: .
    env_file: .env                     # 凭据/开关类（唯一契约源）
    environment:                       # 拓扑类：容器内网固定值，写死
      SPRING_PROFILES_ACTIVE: prod
      POSTGRES_HOST: postgres
      POSTGRES_PORT: "5432"
      REDIS_HOST: redis
      REDIS_PORT: "6379"
    expose: ["9081"]                   # 仅供 prometheus 内部抓取，不发布到宿主机
```

`postgres` 服务的 `POSTGRES_USER` / `POSTGRES_PASSWORD` 改用 §1.3 的超管变量；`grafana` 已是 `${GRAFANA_ADMIN_PASSWORD:?...}` 形态（`docker-compose.yml:95`），保持不变。

⚠️ **实现时的易错点（优先级顺序）**：compose 会**自动**加载根目录 `.env` 用于 `${VAR}` 插值，同时 `env_file:` 会把整个文件注入容器。你当前 `.env` 里是 `POSTGRES_HOST=localhost`、`POSTGRES_PORT=5433`、`SPRING_PROFILES_ACTIVE=dev` —— 若不依赖优先级，容器会拿到本机拓扑值而连不上库。保证正确性的机制是：**服务级 `environment:` 优先级高于 `env_file:`**，故上述拓扑类四项必须写在 `environment:` 里（不可只依赖 `env_file`）。验收第 4 项即验证此点。

### 4.5 k8s 侧对齐（仅为「同一份契约」，改动最小）

| 文件 | 改动 |
|---|---|
| `k8s/configmap.yaml`（现仅 4 个 key） | 补 `POSTGRES_DB`、`POSTGRES_USER=company_rag_app`，与 compose 写死值同名同义 |
| `k8s/secret.yaml` | `POSTGRES_PASSWORD` 由 base64("company_rag_app123456")（`:16`）改为占位提示；补 `REDIS_PASSWORD`；`k8s/generate-secret.sh` 增加「拒绝 `changeme`」与 JWT 强度校验 |
| `k8s/deployment.yaml` | 补 `REDIS_PASSWORD` 注入；补 `containerPort: 9081`（不建 Service）；**`livenessProbe`（`:78`）与 `readinessProbe`（`:87`）的 `port` 由 8080 改为 9081（§3.2.1，漏改则 Pod 反复重启 / 永不就绪）** |
| `k8s/redis.yaml` | 加 `--requirepass`（§4.2） |
| `k8s/initdb-configmap.yaml` | 与 §4.6 的 init.sql 改造同步（其注释已声明「密码由 postgres 主进程 env 覆盖」）。同样受 §4.6.2 约束：initdb 仅在空 PVC 时执行，存量集群需走手动 SQL |
| `k8s/postgres.yaml` | `:42-43` 的 `POSTGRES_PASSWORD` 来自 Secret（超管语义），需另加容器内变量 `RAG_DB_PASSWORD` 指向 Secret 中的**应用口令 key**，供 §4.6 的 `00-init.sh` 读取。k8s 无 compose 插值，靠 Secret key 显式区分两种语义，命名须与 §4.6 一致（`RAG_DB_PASSWORD`） |

### 4.6 `sql/init.sql` 的应用用户口令改为环境变量注入

`sql/init.sql:19-22` 现为 `CREATE USER company_rag_app WITH PASSWORD 'company_rag_app123456';`（硬编码）。改为由环境变量提供：

- `sql/init.sql` 的口令处（`:21`）替换为占位符 `${RAG_DB_PASSWORD}`。**文件路径保持 `sql/init.sql` 不变**（README 与 `.gientech/wiki/` 多篇文档按该路径引用，改名会大面积断链），"模板"只是它此时多了一个待替换占位符。
- 新增 `sql/initdb/00-init.sh`：`docker-entrypoint-initdb.d` 内的 `.sh` 会被官方镜像以超管执行；脚本用 `envsubst` 把 `/opt/rag/init.sql` 渲染到临时文件后 `psql -f` 执行。
- ⚠️ **`envsubst` 必须使用白名单形式 `envsubst '${RAG_DB_PASSWORD}'`，禁止裸 `envsubst`**（本条为**实测结论**，不是推测）。`init.sql` 内含大量 `$` 文本，裸 `envsubst` 会**静默破坏数据**：
  - `init.sql:202-203` 的 admin 口令 bcrypt 哈希 `$2a$10$TOcenEkJxTYAwu6fFcnzDuULyUwDKl1nEbY601V9qRiqZ7o0EAbbO` → 实测被渲染成 **`$2a$10`**（`$10`、`$TOcenEkJxTYAwu6fFcnzDu…` 被当作未定义变量替换为空）。后果：admin 账号**永久无法登录**，且 SQL 执行无报错、初始化"成功"。
  - `init.sql:17,24,212-222` 的 `DO $$` / `AS $$ ... $$ LANGUAGE plpgsql` 实测虽侥幸保留（`$$` 不被识别为变量），但属未定义行为，不可依赖。
  - 白名单形式实测完整保留哈希与 `$$`。脚本内另需 `test -n "$RAG_DB_PASSWORD"` 前置断言，避免口令为空时静默建出**空口令**用户。
- **为何不直接复用 `POSTGRES_PASSWORD`**：postgres 官方镜像容器内的 `POSTGRES_PASSWORD` 已被占用为**超管口令**语义（compose `:10` 即将注入 `POSTGRES_SUPERUSER_PASSWORD` 的值），复用会自相矛盾。故 postgres 服务额外注入一个**容器内变量** `RAG_DB_PASSWORD: ${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is required}`。
- ⚠️ **容器内中转名必须叫 `RAG_DB_PASSWORD`，不得叫 `APP_DB_PASSWORD` 之类仍含 `POSTGRES_` 前缀的名字**，且必须理解下面这条取值链，否则会造出"应用用户口令 = 超管口令"的事故：

  ```
  根 .env 的 POSTGRES_PASSWORD（= 应用口令，company_rag_app 用）
        ↓  compose 在【宿主机插值期】求值 ${POSTGRES_PASSWORD}
  postgres 服务 environment: RAG_DB_PASSWORD: <应用口令>
        ↓  00-init.sh 在容器内读 $RAG_DB_PASSWORD
  CREATE USER company_rag_app PASSWORD '<应用口令>'
  ```

  关键点：`${POSTGRES_PASSWORD}` 由 **compose 在宿主机侧解析**，读的是**根 `.env`**；它**不是**容器内那个表示超管口令的 `POSTGRES_PASSWORD` env。同一个 token 在两处含义完全不同（宿主机侧 = 应用口令 / 容器内 = 超管口令），这是本设计里最容易踩的坑。中转名改用 `RAG_` 前缀彻底脱离 `POSTGRES_*` 命名空间，使误读在字面上不可能发生。
- `RAG_DB_PASSWORD` 只是 postgres 容器内的中转名，**不进入 `.env` 契约**（`.env` 侧仍是唯一的 `POSTGRES_PASSWORD`），与 §1.2「单一契约源」不冲突。

#### 4.6.1 挂载方式：必须逐个文件挂载，禁止挂整个 `./sql` 目录

初稿写的是「改为挂载整个 `./sql:/docker-entrypoint-initdb.d`」，**该做法会导致数据库首次初始化直接失败**，现予纠正。`sql/` 目录实际内容（已 `ls` 并按字母序核实）：

```
sql/fix_set_tenant_id_function.sql        ← 排在 init.sql 之前
sql/hybrid-search-schema-migration.sql    ← 排在 init.sql 之前
sql/init.sql
sql/migrate_vector_store_to_uuid.sql
sql/seed-it.sql                           ← IT 测试种子数据
sql/session-history-tables.sql
sql/migrations/                           ← 子目录，initdb 不递归
```

`docker-entrypoint-initdb.d` 会按**字母序自动执行**目录内所有 `.sql` / `.sh`。挂整个目录的后果：

1. `fix_set_tenant_id_function.sql` 与 `hybrid-search-schema-migration.sql` 两个迁移脚本字母序排在 `init.sql` **之前**执行，此时表还不存在 → 官方 entrypoint 以 `ON_ERROR_STOP=1` 运行，**初始化直接中止，容器起不来**（比"生产库被灌入测试数据"更靠前失败）。
2. 即便侥幸不报错，`seed-it.sql`（IT 测试种子数据，`scripts/run-it.sh:70` 显式引用）与三个迁移脚本也会被灌进生产库。

正确做法 —— 沿用现有单文件挂载风格，只加一个文件，且把模板挂到 initdb 目录**之外**避免被自动执行：

```yaml
  postgres:
    volumes:
      - pgdata:/var/lib/postgresql/data
      - ./sql/init.sql:/opt/rag/init.sql:ro                     # 模板：不在 initdb.d 内，不会被自动执行
      - ./sql/initdb/00-init.sh:/docker-entrypoint-initdb.d/00-init.sh:ro
```

（依赖镜像内含 `envsubst`；pgvector 官方镜像基于 Debian，`gettext-base` 提供该命令。若实测缺失，退路是脚本内改用 `sed` 替换占位符，不引入新依赖。）

#### 4.6.2 `initdb.d` 只在空数据卷上执行一次（存量环境不会被更新）

官方镜像的初始化脚本**仅在数据目录为空时执行**。已有 `pgdata` 卷的环境改完 `init.sql` 后，用户/授权/RLS 状态**不会**被更新。因此：

- **不得把 `docker compose down -v` 写为常规步骤** —— 它会删除数据卷，属破坏性操作。
- 存量环境（含你本机 5433 的库与任何已上线环境）走 **§6.1 的手动一次性 SQL**，这是非破坏性路径。该 SQL 不限于本机 5433：任何已初始化但缺 `company_rag_app` 用户/授权的库（compose 的 `pgdata` 卷、k8s 的 PVC）都可在其中按同样语句以超管执行。
- 只有明确可丢弃数据的本地测试环境才允许 `down -v` 重建，且需操作者自行确认。

⚠️ **风险（数据库/权限，本次最高风险项）**：`init.sql` 内 `GRANT ... TO company_rag_app`（`:75-76,207-209`）依赖该用户**先存在**。改写后必须严格保持「建用户 → 建表 → 授权 → 启用 RLS（`:155-175`）」顺序，顺序错误会**静默漏授权**（应用运行期报 42501）或**静默漏 RLS**（租户隔离失效）。故 §6 验收必须显式包含一次「跨租户查询被数据库拒绝」的实测，不接受仅「应用启动成功」。

⚠️ 手工执行 `sql/init.sql` 的场景（如 §6.1 之外的手动建库）需先自行替换 `${RAG_DB_PASSWORD}`，否则会把字面量当口令建用户。§6.1 的一次性 SQL 用字面占位提示，不受此影响。

### 4.7 回归关卡前置修复：`scripts/run-it.sh` 存在「假绿」

事实二（RLS 回归网）的落地方式是把 `scripts/run-it.sh` 作为本次验收关卡（CI 侧不可行，见 §5）。但核实后发现**该脚本当前不能作为关卡**，两处硬伤：

1. **容器名与实际部署清单不一致** → 关卡会静默不执行。`scripts/run-it.sh:28-29` 默认 `PG_CONTAINER=docker-pgvector-1`、`REDIS_CONTAINER=docker-redis-1`，而 `docker-compose.yml:6,24` 的 `container_name` 是 `company-rag-postgres` / `company-rag-redis`。用本项目的 compose 起库时，`:57-63` 检测不到容器 → 只 warn 后跳过 IT。
2. **跳过时仍以成功退出** → 跳过被误读为通过。`:57-63` 与 `:65` 检测失败仅 `warn`，`seed_pg` 失败也只 `warn`，脚本末尾无条件打印「核心租户隔离回归已通过 ✅」且退出码为 0。

这与本设计要根治的「账面与现实相反」是同一类问题，且直接顶在 §4.6 这个最高风险改动的验收口上，故必须一并修（改动很小，属关卡可用性的前置条件）：

- 容器名默认值改为与 `docker-compose.yml` 一致（`company-rag-postgres` / `company-rag-redis`），仍保留 `PG_CONTAINER` / `REDIS_CONTAINER` 覆盖入口（当前本机实跑的是 `docker-pgvector-1` / `docker-redis-1`，靠环境变量覆盖即可，不破坏现有用法）。
- 新增 `--strict` 模式：PG 容器未检测到、或租户 IT 未真实执行时 → 报错并以非零码退出，末尾成功语仅在真实执行通过后打印。§6 第 5 项验收统一使用 `scripts/run-it.sh --strict`。默认（不带参数）行为保持宽松，避免打断现有本地流程。

### 4.8 本机 5433 PG 的一次性 SQL（用户手动执行）

见 §6.1。

---

## 5. 明确不做（范围外）

| 项 | 不做理由 |
|---|---|
| 租户隔离/RLS 回归测试进 CI（现 `RlsIsolationTest.java:33`、`AuditLogTenantIsolationIT.java:31`、`MultiRetrieveIntegrationIT.java:29` 均被 `@EnabledIfSystemProperty(named="it.pg", matches="true")` 守卫，CI 中静默 Skipped） | CI 平台能力未知（Gitee Go 无 service container 用法证据），且本次唯一威胁 RLS 的改动是 §4.6，由 §4.7 修复后的 `run-it.sh --strict` 承担关卡即可；登记为 §7 P0（含前置调研） |
| 已泄露凭据的处置（镜像仓库口令轮换、`.workflow/*.yml` 明文改为 `${GITEE_USERNAME}` / `${GITEE_PASSWORD}` 变量引用） | 用户裁决暂不处理，仅按 §2.4 登记。注：该口令已在公开仓库历史约 2 个月，轮换是唯一有效处置，删文件无效 |
| JaCoCo 覆盖率门禁收紧（现 `pom.xml:247` 门槛 0.30，且只在默认关闭的 `quality` profile，CI 不加 `-Pquality`） | 属工程质量而非部署链；上线前加门禁有被覆盖率卡住的风险。登记为 §7 P1 |
| k8s 的 HPA / Ingress / NetworkPolicy / PodDisruptionBudget；Prometheus + Alertmanager + Grafana 的 k8s 清单；Grafana dashboard JSON（仓库当前一个都没有） | ROADMAP L3「生产环境高可用部署」，单独立项 |
| 真实告警发信渠道（换 SMTP 服务商或 webhook） | 需外部账号决策，单独立项 |
| git 历史敏感信息清除（`git filter-repo` + 强推） | 影响所有协作者，需用户单独批准 |
| plan 文档勾选框与代码状态漂移的批量回填（如 `docs/superpowers/plans/2026-09-22-mcp-dynamic-loading.md` 42/42 未勾而 `McpHealthScheduler` 已落地） | 文档治理，与本设计目标正交 |

---

## 6. 验收标准

| # | 验收项 | 验证方式（窄命令，不跑全量套件） |
|---|---|---|
| 1 | prod fail-fast 生效 | 新增 `ProductionConfigValidatorTest`（company-rag-common）：① prod + 缺失 key → 抛 `IllegalStateException`；② prod + 完整配置 → 通过；③ dev + 缺失 → 不抛；④ prod + `POSTGRES_PASSWORD=company_rag_app123456` → 抛。仅运行该测试类 |
| 2 | 指标名自检可用 | ① 修复前对 8080 运行 `scripts/check-alert-metrics.sh` → 退出码 2（端点不可达：401 或 404 均归此类），证明脚本能区分「抓取失败」与「指标缺失」；② 修复后对 9081 运行 → 退出码 0（**此项同时验证 §3.4 的归一化规则正确：若误剥 `_seconds`，此处必失败**）；③ 临时在 `prometheus-rules.yml` 加一条引用假指标 `rag_nonexistent_total` 的规则再运行 → 退出码 3 并列出该名，随后撤销该临时改动 |
| 3 | **管理端口行为（§3.2 前提假设；须在其余实现前先行实测）** | 实测并**记录** 4 个状态码，不预设具体值：`curl -o /dev/null -w %{http_code}` 分别访问 `localhost:9081/actuator/prometheus`、`localhost:9081/actuator/health/liveness`、`localhost:8080/actuator/prometheus`、`localhost:8080/actuator/health/liveness`。判据：**9081 的两个必须 200**（否则 management 上下文自带安全配置拦截，需按 §3.2 处置或退回方案 A）；**8080 的 prometheus 必须非 200**（401 与 404 均满足"不对外暴露"，取决于 Security 链与 handler 的匹配顺序，不作为判据） |
| 4 | compose 一键起 | 干净工作树 `docker compose up --build` → `localhost:8080/api/...` 任一业务接口可用；**`docker inspect company-rag-app` 的 Health = healthy**（验证 §3.2.1 的 compose `:47` 与 `Dockerfile:99` 已迁 9081）；Prometheus `up{job="company-rag"}` = 1；`rag_requests_total` 有值；Redis 带密码连接成功（应用日志无 AUTH 错误）；**`docker compose logs postgres` 无 initdb 报错**（验证 §4.6.1 未误挂整个 `sql/` 目录） |
| 5 | **RLS 未被削弱（本次最高风险项的关卡）** | **`bash scripts/run-it.sh --strict` 全绿**，覆盖 `RlsIsolationTest` 三条断言（设 `app.tenant_id` 仅访问本租户、未设时返 0 行、越权 INSERT 被 `WITH CHECK` 拒绝）及 `AuditLogTenantIsolationIT`。§4.7 已把脚本默认容器名对齐 compose 的 `company-rag-postgres` / `company-rag-redis`，**照抄即可，不必设环境变量**；只有本机仍跑旧容器（当前实跑为 `docker-pgvector-1` / `docker-redis-1`）时才需前缀覆盖 `PG_CONTAINER=… REDIS_CONTAINER=… bash scripts/run-it.sh --strict`。**用新 compose 起容器时不要加该覆盖** —— 指向不存在的容器会被 `--strict` 判为失败。关卡本身须先做**反向验证**：临时停用某张表的 RLS 后运行，脚本必须非零退出（证明关卡真的会拦，而不是又一次"账面通过"）。附加人工确认：`SELECT rolsuper FROM pg_roles WHERE rolname='company_rag_app'` 为 false |
| 6 | 本机 dev 不被打断 | 执行 §6.1 后 `mvn -pl company-rag-bootstrap spring-boot:run` 起得来，能列文档；改 `.env` 的 `POSTGRES_DB` 能生效（验证 §1.1 根因 B 已修） |
| 7 | 编译不回归 | `mvn -o -q -pl company-rag-common,company-rag-bootstrap -am -DskipTests compile` |
| 8 | 占位符判定口径不漂移（§2.2 / §1.2） | 用**同一组样本值**分别喂 `ProductionConfigValidatorTest` 与 `scripts/preflight.sh`，断言两者判定结果逐条一致（同一值不得一边放行一边拦截）。样本须覆盖全部四个标记：① `your_dashscope_api_key_here`；② `sk-your-dashscope-api-key`；③ **`default_dashscope_api_key`**（`application-prod.yml:22` 的真实 yml 默认值，最易漏）；④ `<your_strong_database_password_here>`；⑤ 一个真实格式的强口令 → 仅 ⑤ 放行。①–④ 须被**两个实现同时**判为占位符 |
| 9 | 镜像不含密钥文件（§4.3） | `docker build` 后 `docker run --rm <image> sh -c "ls -a /app /build 2>/dev/null"` 无 `.env*`；并在 builder 阶段内 `ls /build/.env` 必须报不存在（证明 `.dockerignore` 生效）。同时 `docker history <image>` 输出中不含 `COPY . .` 之后的密钥文件条目 |
| 10 | 初始化未破坏种子数据（§4.6 的 `envsubst` 白名单） | 空卷 `docker compose up postgres` 后：`SELECT count(*) FROM sys_user WHERE username='admin'` 为 1，且 `SELECT password FROM sys_user WHERE username='admin'` 的值**长度 > 10 且以 `$2a$10$` 开头后接完整 53 字符**（若被 `envsubst` 截断则只剩 `$2a$10`）；随后用 admin/admin123 实际登录一次接口验证 |

⚠️ **第 5 项的两个前置条件**：① 必须先执行 §6.1（本机 5433 需存在 `company_rag_app`）；② **必须以 `company_rag_app` 身份跑，不得用 `postgres`** —— `run-it.sh:31-32` 的默认值已是 `company_rag_app`，但你本机 `.env` 当前是 `POSTGRES_USER=postgres`；若沿用该值，超级用户会绕过 RLS 策略，测试结论完全无效（这正是本项目反复出现的"账面通过"形态）。

⚠️ **第 3 项必须先于 §3.2 的实现执行**：它是 D3 的唯一实测依据，结论会影响 §3.2.1 的三处探针改动是否成立。

### 6.1 本机 5433 PG 一次性 SQL

以超管在**本机 5433 的 `company_rag` 库**执行（口令自定，需与 `.env` 的 `POSTGRES_PASSWORD` 一致）：

```sql
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'company_rag_app') THEN
    CREATE USER company_rag_app WITH PASSWORD '<与 .env 的 POSTGRES_PASSWORD 相同>';
  ELSE
    ALTER USER company_rag_app WITH PASSWORD '<与 .env 的 POSTGRES_PASSWORD 相同>';
  END IF;
END $$;

-- public 系统表授权（对齐 sql/init.sql:75-76,207-209）
GRANT USAGE ON SCHEMA public TO company_rag_app;
GRANT SELECT ON public.sys_tenant TO company_rag_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.sys_user, public.audit_log TO company_rag_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO company_rag_app;

-- 各租户 schema 授权（对齐 TenantServiceImpl.java:154-158 的运行期授权）
-- 对每个已存在的 tenant_{code} schema 重复执行：
--   GRANT USAGE ON SCHEMA tenant_x TO company_rag_app;
--   GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA tenant_x TO company_rag_app;
--   GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA tenant_x TO company_rag_app;
--   ALTER DEFAULT PRIVILEGES IN SCHEMA tenant_x GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO company_rag_app;
```

⚠️ 若本机 5433 的库此前一直以 `postgres` 超管运行，其租户 schema 的表 owner 为 `postgres`；上述授权覆盖既有对象，但**新建**表依赖 `ALTER DEFAULT PRIVILEGES` 对该 schema 生效 —— 该语句只对**执行者（postgres）后续创建**的对象生效，与 `TenantServiceImpl.java:157` 的运行期行为一致，故无需额外处理。执行后须跑 §6 第 5、6 项确认。

---

## 7. 后续阶段登记（不在本设计范围）

1. **P0** 租户隔离/RLS 回归网进 CI。**前置调研**：本仓库无 `.github/workflows`，仅 Gitee Go 两份配置（`.gitee/workflows/ci.yml` 新版、`.workflow/流水线 -202607241741.yml` 旧版重复），二者只用 `build@maven` / `build@docker`，**未见 service container 用法**；能否在 Gitee Go 起 pgvector 并灌 `init.sql` + 建租户 schema 未知。调研结论决定「Gitee Go 内实现」或「迁 GitHub Actions（有 `services:` 原生支持）」。在此之前，该回归网由 §4.7 修复后的 `scripts/run-it.sh --strict` 在本地/§4.6 改动时承担。
2. **P1** 质量门禁进构建主线：`-Pquality` 进 CI，JaCoCo 门槛按实际覆盖率阶梯收紧至 ROADMAP 承诺值。
3. **P2** 真实告警通知渠道。
4. **P3** k8s 高可用（HPA/Ingress/NetworkPolicy/PDB）+ 可观测性组件的 k8s 清单 + Grafana dashboard。
5. **P3** SQL 单一事实来源：`sql/init.sql`、`TenantServiceImpl.java:178-288`（新租户建表）、`SchemaMigrationConfig.java`（6 个存量迁移 runner）三处收敛，并处理 Flyway 被 `CompanyRagApplication.java:27-30` 显式 exclude 造成的「配置声明与实际执行相反」。
