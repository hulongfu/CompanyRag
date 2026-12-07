# CompanyRag - 企业知识库RAG系统

[![Gitee Go CI](https://gitee.com/LongHuDaoChang/CompanyRag/badge/ci.svg)](https://gitee.com/LongHuDaoChang/CompanyRag/ci)

> 企业级知识库检索增强生成(RAG)系统，基于 Spring AI（OpenAI 兼容，模型供应商可插拔）+ PGVector

## 系统架构

```
┌─────────────────────────────────────────────────────────────────────┐
│                         Client (Browser)                           │
│              Vue3 + Element Plus (内嵌于Spring Boot)                │
└──────────────────────────────┬──────────────────────────────────────┘
                               │ HTTP / SSE
┌──────────────────────────────▼──────────────────────────────────────┐
│                    Nginx (可选反向代理)                               │
└──────────────────────────────┬──────────────────────────────────────┘
                               │
┌──────────────────────────────▼──────────────────────────────────────┐
│                    CompanyRag Application :8080                      │
│                                                                     │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────────────┐   │
│  │ Web 层   │  │ RAG 核心 │  │ Agent   │  │ 可观测性          │   │
│  │ REST API │  │ 混合检索 │  │ MCP工具 │  │ Prometheus +      │   │
│  │ 页面路由 │  │ Rerank   │  │ 数据库  │  │ Micrometer        │   │
│  │          │  │ 流式回答 │  │ 代码检索│  │                   │   │
│  └──────────┘  └──────────┘  └──────────┘  └──────────────────┘   │
│                                                                     │
│  ┌──────────┐  ┌──────────┐  ┌────────────────────────────────┐    │
│  │ 多租户   │  │ 文档解析  │  │ 熔断限流                       │    │
│  │ Schema隔离│  │ Tika    │  │ Resilience4j + Redisson缓存    │    │
│  │ 行级安全  │  │ 语义切分 │  │                               │    │
│  └──────────┘  └──────────┘  └────────────────────────────────┘    │
└──────────────┬──────────────────────┬───────────────────────────────┘
               │                      │
               ▼                      ▼
┌─────────────────────────┐  ┌─────────────────────────┐
│     PostgreSQL +        │  │        Redis            │
│     PGVector            │  │   (缓存 / 限流 / 会话)   │
│   (业务数据 / 向量数据)   │  │                         │
└─────────────────────────┘  └─────────────────────────┘
               │
               ▼
┌──────────────────────────────────────────────────────────────────────┐
│              LLM / Embedding（OpenAI 兼容，供应商可插拔）              │
│   Chat 默认通义千问 qwen-max ｜ Embedding 默认硅基流动（可独立配置）   │
└──────────────────────────────────────────────────────────────────────┘
```

## 核心特性

### 📐 多租户架构
- **用户 - 租户关联表**：`sys_user` 在 `public` schema，通过 `sys_user_tenant_rel` 关联多租户（多对多）
- **Schema 隔离**：每个租户独立 Schema，数据物理隔离
- **行级安全 (RLS)**：业务表（rag_document/doc_chunk/rag_session/rag_session_meta）使用 RLS 行级安全策略，通过 GUC `app.tenant_id` 控制访问
- **向量存储**：`vector_store` 表仅通过 Schema 隔离（不启用 RLS，由 PgVectorStore 直连 JDBC）
- **权限控制**：支持 admin / user / viewer 三种角色
  - **平台级超级管理员**：系统唯一 admin 账号，管理所有租户（通过 SQL 初始化脚本创建）
  - **普通用户**：由 admin 创建，关联到指定租户（user/viewer 角色）
- **租户切换**：前端管理 `currentTenantId`，API 调用通过 `X-Tenant-Id` 头传递，后端验证 JWT 中的 `tenantIds`
- **安全加固**：使用专用数据库用户 `company_rag_app`（非超级用户），移除 RLS 策略中的 `postgres` 后门
- **自动关联**：admin 创建租户时自动建立与该租户的关联（通过 `sys_user_tenant_rel`）
- **默认租户**：首次部署时自动创建 `tenant_default` 租户，供 admin 首次登录使用

### 🔄 RAG全链路
1. **文档解析**：Apache Tika 自动识别 PDF/DOCX/TXT/MD/HTML
2. **语义切分**：三种切分策略可选
3. **向量化**：OpenAI 兼容 Embedding 模型（默认硅基流动）→ PGVector(HNSW索引)
4. **混合检索**：向量检索 + 关键词检索加权融合
5. **重排序**：Cross-Encoder Rerank 提升Top-K准确率（硅基流动 BAAI/bge-reranker-v2-m3 模型）
6. **流式回答**：SSE 流式输出

### 🎯 切分策略对比 (工程亮点)

| 策略 | 原理 | 适用场景 | Token利用率 |
|------|------|---------|------------|
| **语义切分 (RSE风格)** | 按Markdown标题/段落边界递归切分 | 结构化文档(技术文档/手册) | ⭐⭐⭐⭐⭐ |
| **滑动窗口** | 固定大小 + 重叠 + 句边界感知 | 通用文本 | ⭐⭐⭐⭐ |
| **固定大小** | 按字符数切分 | 无结构文本 | ⭐⭐⭐ |

### 🤖 Agent能力
- **数据库查询**：通过自然语言查询业务数据
- **代码检索**：在项目源码中搜索代码片段
- **API文档生成**：动态扫描Spring端点生成文档

### 🌐 MCP 服务器状态（管理员专属）
- **页面**：`http://localhost:8080/mcp-status`（首页顶栏 🌐 按钮），表格展示每个 MCP 客户端的 `clientId`、连接状态、工具数、已注册工具名列表、最近一次探活结果。
- **接口**：`GET /api/mcp/status`（`@PreAuthorize(hasRole('ADMIN'))`），数据来自 `McpClientRegistry.statusSnapshots()` 内存快照。
- **用途与判读**：Agent 报「找不到某个 MCP 工具」时，先看这里对应 `clientId` 是否「已连接」以及工具数是否为 0。配置了 MCP server 但进程未启动时，这里显示未连接，同时日志会周期性打印 `MCP Client [xxx] 获取工具列表失败/初始化失败`——**该报错只影响对应 MCP 工具，与文档发布、评估等链路无关**，把对应 server 起起来即可。

### 📊 可观测性
- Prometheus 指标埋点：请求数/延迟/召回率/Token消耗
- Grafana 可视化面板
- Actuator 健康检查

### 🛡️ 工程保障
- **熔断**：Resilience4j CircuitBreaker 保护LLM调用
- **限流**：每租户速率限制
- **超时控制**：LLM调用超时30秒
- **两级缓存**：Redis + 热点检测

### 💬 会话历史
- 多轮对话会话管理（`rag_session_meta` 会话元信息 + `rag_session` 对话明细，父子结构）
- 会话列表查询（分页 + 关键词/标签搜索）、详情查看、创建 / 删除 / 更新
- 混合保存策略：首次实时落库，后续异步批量更新；多租户 RLS 行级安全
- **回答反馈（👍 / 👎）**：首页每条助手回答下方有一对反馈按钮，点击调 `POST /api/chat/feedback`（参数 `sessionId` / `sessionRowId` / `feedback`），写入 `rag_session.feedback`（1=赞、-1=踩、0=无）。**同一按钮再点一次即取消**（置 0）。这是「答案质量闭环」唯一的样本来源，不打反馈则回归抽不到样本，详见下文评估页使用说明。
- 实现路径：Superpowers 工作流（设计稿 + 实现计划 + 代码），REST API 见 `/api/session`

### 📄 文档管理页（`/documents`）
- **入口**：该页**没有首页顶栏按钮**，需直达 URL 或从审批中心页的「文档管理」跳转进入。首页侧栏另有轻量文档列表（用于选库对话），功能不及本页完整。
- **列表**：`GET /api/document/page?page=&size=&keyword=&pipelineStatus=&publishStatus=` 服务端分页 + 筛选（项目未启用 MyBatis-Plus 分页插件，由 Service 手写 LIMIT/OFFSET + count）。页面提供文件名搜索、处理状态与发布状态筛选、分页控件。`/api/document/list` 仍保留全量返回，供首页侧栏轮询与管理后台统计使用。同时呈现两个互不替代的状态——ETL 处理进度（`status`：处理中 / 已完成）与发布状态（`publish_status`：NONE / PENDING_APPROVAL / PUBLISHING / PUBLISHED / REJECTED / EXPIRED）。上传解析进度看前者，能否被检索命中看后者。首页侧栏只做本地搜索并最多渲染 20 条，全量 `documents` 保留在内存以维持后台任务轮询。
- **送审发布**：`POST /api/document/{id}/publish-approval`，仅当当前 `publish_status` 允许送审时按钮才出现（前端按状态判定）。审批模式（`publish.approval.enabled=true`）下进入「发布审批」流程；免审模式下走全流程直接生效。
- **下架**：仅 admin 且文档为 `PUBLISHED` 时可见，`POST /api/document/{id}/unpublish?reason=...`。
- **删除**：`DELETE /api/document/{id}`。
- **失败补跑**：状态为 FAILED 且有 `taskId` 的文档显示「重跑」按钮（viewer 不可见），调 `POST /api/document/{taskId}/retry-step`；重跑成功后自动清除「状态未知」并恢复轮询。直接调接口的写法同样有效（admin/user）。卡在「处理中 / 生效中」的排查见「常见问题排查 → 6」。

### 👤 用户管理（管理员专属）
- **多租户关联**：用户可以关联多个租户（通过 `sys_user_tenant_rel` 表多对多关联）
- **角色权限**：支持 admin（管理员）/ user（普通用户）/ viewer（访客）三种角色
- **CRUD 操作**：仅管理员可访问用户管理界面，支持创建/查询/编辑/删除用户
- **级联删除**：删除用户时自动清理 `sys_user_tenant_rel` 关联数据
- **密码加密**：使用 BCrypt 强哈希存储，支持创建时设置初始密码、编辑时可选修改
- **筛选查询**：支持按角色/租户/状态/用户名模糊搜索
- **实现路径**：Superpowers 工作流，REST API 见 `/api/user`

### 🛡️ 审计日志（管理员专属）
- **平台级落库**：`public.audit_log` 平台级表，独立于租户 Schema（`sys_tenant`/租户业务表豁免租户隔离），记录全租户风险动作
- **分级双轨写入**：认证等关键事件同步落库（REQUIRES_NEW 独立事务）；工具/技能/MCP 等高频动作异步写入（有界队列批量落库），不阻塞主流程
- **统一埋点**：AOP 切面自动采集（`@AuditLog` 注解）+ 手动 `AuditLogService.record()` 双通道
- **覆盖动作**：登录 LOGIN / 登出 LOGOUT / 登录失败 LOGIN_FAILED、文档上传 UPLOAD_DOCUMENT、Agent 工具（EXECUTE_TOOL / DATABASE_QUERY / DOWNLOAD / CODE_SEARCH / MCP_TOOL）、知识库检索 KNOWLEDGE_BASE_SEARCH
- **管理员只读查询**：平台管理员可分页查询全部租户的审计记录（`/api/admin/audit-logs`），支持动作类型/租户/用户/时间区间筛选
- **审计页面**：访问 `http://localhost:8080/audit-log.html`（需 admin 权限），筛选区支持租户/用户下拉选择、动作类型与时间区间过滤
- **实现路径**：Superpowers 工作流（设计文档 + 6 项实现计划），REST API 见 `/api/admin/audit-logs`

### 🤖 回答评估
- **三维评估**：relevancy（相关性）/ correctness（正确性）/ faithfulness（忠实度）三个维度独立判定，合成综合 pass（三维全过）与平均 score（0~1）
- **判定算法**：中文免分词的**字符二元组覆盖**度量（与 LLM 解耦的可观测规则式启发式）——relevancy 看回答命中查询的比例，faithfulness 看回答命中检索正文的比例（阈值 0.15 + `citations=` 来源门槛，防「答非所问仍判忠实」）
- **双写存储**：Redis 即时缓冲层（租户键前缀 + 24h TTL）+ 每租户 Schema 的 `answer_eval_result` 表落库（RLS 租户隔离，含 `idx_answer_eval_tenant_time` 索引）
- **两种触发**：手动评估（评估页/接口，source=manual）；在线自动评估（对话后异步，source=online）
- **两个开关别混淆**（缺一即整块功能不可用）：
  - `rag.eval.enabled`（默认 **true**）：评估能力**装配总开关**。`EvalController` 上是 `@ConditionalOnProperty(name="rag.eval.enabled", havingValue="true")`，置 false 则 `/api/eval/**` 全部 404、评估页所有请求报错；同时 `rule-version` 变非必填（否则启动即 `IllegalStateException`）。
  - `rag.eval.online-enabled`（默认 **false**，环境变量 `RAG_EVAL_ONLINE_ENABLED`）：只管**对话后在线自动抽样评估**是否触发，与端点装配无关。想让每轮对话自动产生 `source=online` 记录需显式打开（`application-dev.yml` 已开）。
- **落库铁律**：跨线程落库强制校验 `AnswerCase.tenantId` 非空，杜绝异步线程 ThreadLocal 丢失租户导致 `tenant_id=0` 永久不可见
- **实现路径**：Superpowers 工作流，代码见 `company-rag-rag/.../eval/answer/`，评估页见 `eval.html`

#### 🎯 答案质量闭环（反馈联动 + 数据集 + 回归 + 历史）
- **概述**：在三维评估之上闭环「人工反馈 → 指标回归」链路——把带人工标签（`rag_session.feedback`：1=`+1` 好评、`-1` 差评、0=无反馈）的会话抽取成可评估样本集，对抽到的样本按当时的评估口径**重跑一遍**生成离线质量快照（`eval_regression_report`），并支持分页回看回归历史，回答质量是否随算法演进而提升由此可量化追踪。
- **反馈联动（样本来源）**：`rag_session` 增 `feedback SMALLINT NOT NULL DEFAULT 0` 列 + `idx_<schema>_session_feedback` 索引；人工在会话尾打正/负反馈即成为回归样本的候选池
- **数据集抽取** `POST /api/eval/dataset`：取 `feedback<>0` 的会话，`DISTINCT ON (session_row_id)` 每个会话仅取最新一条已评估记录，JOIN `answer_eval_result` + `rag_session`，时间范围 `from/to` 过滤，外层按 `create_time DESC LIMIT`；返回 `LabelledEvalSample[]`（query/context/answer/tenantId/persistedPass/persistedScore/humanLabel/sessionRowId/evalId/createTime）
- **回归重跑** `POST /api/eval/regression`：对抽到的样本按一致性、`evaluateNoCache`（不写 Redis、不落 `answer_eval_result`，避免污染主链路）重算三维判定，落一份含 `datasetFingerprint`（样本 sessionRowId 排序拼接的 MD5）+ `ruleVersion` + TP/TN/FP/FN 四格与 accuracy/precision/recall/F1/negativeRecall/passRate/avgScore/三维一致率/persistedPassAgree 的快照
- **一致性关键点**：重跑路径与手动/在线评估收敛到同一私有入口 `doEvaluate`（顺序 relevancy→correctness→faithfulness，score=三维布尔均值 0~1），保证「当时怎么判的、回归就当怎么判」
- **回归并发安全**：Service 内按租户 `ConcurrentHashMap<Long,ReentrantLock>` 串行化（先判空、0 样本不建锁不落快照），`tryLock(30s)` 失败抛 409 `BizException`；多副本部署可将进程内锁升级为 Redisson RLock
- **历史查询** `GET /api/eval/history`：手写 `LIMIT/OFFSET` + 独立 count 分页（`page<=0→1`、`pageSize<=0→50`、超 `historyPageMax` 收敛 200），返回 `{records, total, size, current}`
- **表**：每租户 Schema 的 `eval_regression_report`（HNSW 无关，RLS 租户隔离 + `idx_..._eval_rep_tenant_time` 索引），迁移由 `SchemaMigrationConfig` 第 6 份 runner `migrateEvalRegressionReportTable` 对所有存量租户 Schema 执行
- **配置**（`rag.eval.*`，见 `EvalProperties`）：`dataset-limit-default=50`/`dataset-limit-max=200`/`history-page-max=200`/`regression-lock-timeout-ms=30000`/`rule-version`（`enabled=true` 时必填）
- **权限与租户**：写侧三接口 `run` / `dataset` / `regression` 与 `history` 为 `@PreAuthorize(hasAnyRole('ADMIN','USER'))`；读侧 `result` / `results` / `stats` 仅 `isAuthenticated()`（viewer 可看结果与统计，不能手动评估与跑回归）。`run` 的租户取 `X-Tenant-Id` 请求头（缺失直接报错），`dataset` / `regression` / `history` 走 `TenantContext`（JWT 过滤器解析，**不读** `X-Tenant-Id`），`dataset`/`regression` 0 样本返回 `R.fail(200,"无匹配样本")`（data=null 语义）
- **实现路径**：Superpowers 工作流（spec `2026-09-27-answer-quality-loop-design.md` v5.15 + plan），代码见 `company-rag-rag/.../eval/answer/`（`AnswerEvaluationService` 的 `dataset/regression/history`、`EvalRegressionReportEntity/Mapper`），页面入口见 `eval.html`「回归闭环」卡片

##### 📖 评估页使用说明（操作步骤）

> 入口：登录后首页右上角「📊 评估」按钮，或直达 `http://localhost:8080/eval`。页面上半部分是「手动评估 + 评估结果」，下半部分是「🔄 回归闭环」卡片（viewer 角色看不到该卡片）。所有数据均按**当前租户**隔离，切换租户后需刷新页面。

**A. 手动评估一条回答**

1. 在「从会话带入」下拉里选一条历史会话，问题 / 回答 / 上下文会自动填入（取该会话**最后一条**助手回答；旧版本遗留的裸 32 位 hex / UUID 脏上下文会被自动置空，不会污染评估）。也可不选会话、直接手工粘贴三段文本。
2. `query` 与 `answer` 为必填，`context` 可留空——但留空时**忠实度（faithfulness）无检索正文可比**，结果会明显偏低甚至判不通过，属预期而非缺陷；要评估忠实度请把当时的检索上下文一并贴上。
3. 点「提交评估」→ 弹窗/列表出现该条记录（`source=手动`），同时写入 Redis 缓冲与 `answer_eval_result` 表。
4. 想看某条为什么没过：点该行「详情」，可对照三维分与当时的 query / answer / context 原文。

**B. 看评估结果与统计**

- 顶部四个卡片（评估总数 / 通过率 / 平均分 / 平均相关性）是**全量统计**，不随下方筛选变化。
- 「评估结果」筛选区：`来源` 为前端二次过滤；`开始/结束时间` 也在前端比对；点「查询」重新拉取，「刷新」重载统计 + 列表。
- ⚠️ 已知边界：列表固定拉最近 **200** 条再在前端过滤，超出 200 条的历史记录不在筛选范围内。要查更早数据或做全量统计，直接用接口 `GET /api/eval/results?from=2026-09-01T00:00:00&to=2026-09-30T23:59:59&limit=200`（后端支持 `from/to`，可翻页式缩小时间窗）。

**C. 回归闭环（重点：改完评估规则后验证质量有没有退化）**

按顺序做，缺一步都会得到空结果：

1. **先攒人工标签**：回首页对话，在助手回答气泡下方点 👍 / 👎（写入 `rag_session.feedback`，1=赞、-1=踩、再点一次取消=0）。这是唯一的样本来源，**没有打过分的评价，回归时一条都抽不到**。
2. **让样本有评估记录**：抽数据集要求该会话**已经存在评估结果**。所以要么打开 `rag.eval.online-enabled=true` 让对话自动生成在线评估，要么回到 A 步把这条会话手动评估一遍。
3. 在「回归闭环」卡片选**时间范围**（必填，不选会提示「请选择时间范围」；后端 `from/to` 缺省会 400）与**样本数**（1~200，默认 50）。
4. 点「抽取数据集」→ 核对表格：`人工标签` 是你打的赞/踩，`落库通过`/`落库分` 是**当时**的评估结论。条数为 0 说明第 1、2 步没做到，或时间窗太窄。
5. 点「回归重跑」→ 用**当前**规则对同一批样本重算（不写 Redis、不落 `answer_eval_result`，不污染主链路），落一份快照并自动刷新历史。提示「无匹配样本，未落快照」= 没抽到样本。
6. 看回归报告：
   - `准确率 accuracy` = 判定与人工标签一致的比例，**改规则前后主要盯这个**。
   - `混淆矩阵 TP/TN/FP/FN`：以「人工 👍 = 正类」为基准。TP=人赞且系统判过；TN=人踩且系统判不过；**FP=人踩但系统判过（放水）**；**FN=人赞但系统判不过（过严）**。四格之和 = 样本数。
   - `精确率/召回率/F1` 针对正类（好回答）；`负类召回 negativeRecall` 看「踩的回答有多少真被抓出来」；`落库一致率 persistedPassAgree` 是重跑结论与当时落库结论的一致比例，**换规则版本后它下降是正常现象**（说明新规则确实改了判定）。
   - `指纹 datasetFingerprint` 由样本 `sessionRowId` 排序拼接取 MD5：**两次回归只有指纹相同，指标才可直接对比**；指纹变了说明样本集变了，指标差异不能归因于规则。
   - `规则版本 ruleVersion` 来自 `rag.eval.rule-version`。改判定逻辑必须同步升版本号（v1.0→v1.1），否则历史快照会被误标成同一批规则。
7. 点「刷新历史」分页回看历次快照（默认每页 20 条，上限 200），对比不同 `规则` 列的准确率/F1 走势。

**D. 常见报错对照**

| 现象 | 原因与处理 |
|------|-----------|
| `/api/eval/**` 全 404 | `rag.eval.enabled=false`，评估端点未装配。置 true 后重启（此时 `rule-version` 也必填）。 |
| 启动即 `IllegalStateException: rule-version 缺失` | `enabled=true` 但没配 `rag.eval.rule-version`，补一个版本号。 |
| 手动评估提示「无权限执行该操作」 | 当前是 viewer 角色（只读）。用 admin/user 账号。 |
| 回归提示 409 / 锁等待超时 | 同租户已有回归在跑，默认等 30s（`regression-lock-timeout-ms`）。稍后重试即可。 |
| 回归报告分数与之前手动评估那次不一样 | 属预期：回归走 `evaluateNoCache` 且用**当前**规则重算，缓存与旧规则结论不参与。 |
| 「抽取数据集」一直 0 条 | 该时间窗内没有「点过赞/踩 **且** 有评估记录」的会话。回到 C 的第 1、2 步。 |

### 🧩 通用工作流底座（company-rag-workflow）

> 基于 Spring AI `CompiledGraph` 的流程编排底座，支撑「文档发布审批」等业务流。详见 spec `2026-10-19-workflow-infra-design.md`。

- **能力**：按 `(graphId, tenantId)` 缓存已编译图与 checkpoint 持久化器；启动流程、在人工门挂起、审批决策后自动 resume、超时对账收敛。
- **多租户安全**：`TenantAwareDataSource` 在取连接时按租户设 `search_path` + `app.tenant_id`（与 `TenantSchemaInterceptor` 同构，空租户 fail-fast）；`TenantAwarePostgresSaver` 仅覆写连接注入，checkpoint 表按租户去重创建（容忍已存在/无属主权限）。
- **checkpoint 两张表**（工作流基础设施专用）：
  - `workflow_instance`：流程实例（id / graph_id / status：RUNNING·INTERRUPTED·COMPLETED·FAILED·EXPIRED / current_node / thread_id 等）
  - `workflow_approval_task`：审批单（instance_id / node_id / approver_role / status：PENDING·APPROVED·REJECTED·EXPIRED / payload_json / decision_reason / document_id 等）
- **对账收敛**：`WorkflowReconcileJob`（每小时）把超时（`publish.approval.timeout-hours`，默认 24h）的 PENDING 单连同实例置 EXPIRED；带 `document_id` 时经 common 事件 `ApprovalExpiredEvent` 解耦（workflow 模块不依赖 document，满足 R1）。
- **API**（`/api/workflow`、`/api/approvals`、`/api/workflow/definitions`）：
  - `POST /api/workflow/{graphId}/start`、`GET /api/workflow/{instanceId}`（`WorkflowController`，**无类级 `@PreAuthorize`**，仅受「已认证」兜底）
  - `GET /api/approvals?role=`：待办列表（类级 `@PreAuthorize(hasAnyRole('ADMIN','USER'))`，返回**裸数组**、无分页）
  - `POST /api/approvals/{id}/approve`、`POST /api/approvals/{id}/reject?reason=`
  - `POST /api/approvals/{id}/resume-retry?decision=`：**resume 失败重试**。`decision` 默认 `false` 是 fail-closed——宁可让审批人多点一次「通过」，也绝不因重试把拒绝翻成通过
  - `GET /api/approvals/history`：**仅 ADMIN**（比类级更严，防 USER 看到全租户审批记录与拒绝理由）
  - `GET /api/workflow/definitions`、`GET /api/workflow/definitions/{graphId}`（list/detail）：`@PreAuthorize("isAuthenticated()")`，普通审批人可读流程名（`approval-center.html` 依赖，收紧会退化成 graphId）；返回体按角色裁剪：ADMIN 拿完整实体，非 ADMIN 仅 `graphId/name/description/status`，不暴露 `specJson`/`inputSchema`
  - `POST /api/workflow/definitions`、`PUT|DELETE /api/workflow/definitions/{graphId}`、`POST .../{graphId}/toggle`、`POST .../import-canvas`：均为 `@PreAuthorize("hasRole('ADMIN')")`，定义写入是管理动作；页面 `/workflow-definitions` **不设方法级鉴权**——顶级导航带不出 Authorization header，加了会让管理员自己拿到 403 JSON，改由页面挂载时按 `localStorage.role` 拦截 + 上述写 API 硬门禁承担
- **与 Agent 工具审批门的区别（两套独立机制，刻意不合并）**：工具审批走 `tool_approval_request` 表 +「工具审批」Tab（Agent 高危工具执行前人工门，`AgentTool.requiresApproval()`）；通用工作流走 workflow 两表（围绕 `rag_document.publish_status` 状态机、以及 DSL 里的 `interrupt` 人工门）。均按 `X-Tenant-Id` 隔离，页面在 `approval-center.html` 分三个 Tab。
- **⚠️ 同一张 `workflow_approval_task` 表承载两类业务单**：靠 `document_id` 是否为空区分——非空是「文档发布审批」，为空是「通用流程审批」（DSL `interrupt` 人工门产生的单没有文档）。前端据此把 `GET /api/approvals` 的一次返回分流到两个 Tab，接口本身**不区分**、也没有过滤参数。
- **实现路径**：Superpowers 工作流，代码见 `company-rag-workflow/.../`（`engine/`：`WorkflowGraphRegistry`·`TenantAwareDataSource`·`TenantAwarePostgresSaver`·`WorkflowStateSerializer`；`service/`：`WorkflowInstanceService`·`WorkflowApprovalService`；`job/WorkflowReconcileJob`）。

### 🧩 租户可选工作流（Agent 自主选流程，一期）
- **能力**：管理员在 `/workflow-definitions` 页维护租户级 JSON DSL 工作流（start/llm/knowledge/http/condition/template/set_var/interrupt/end 节点）；启用后每个租户的 Agent 自动把本租户启用中的定义暴露为工具，由 LLM 自主决定是否调用。定义**写接口仅 ADMIN**，页面由前端 role 检查挡普通用户（后端页面路由必须 permitAll——`window.location.href` 带不出 JWT header，加方法级 ADMIN 校验会让管理员本人 403）；读接口保持登录可读（审批中心展示流程名）且对非 ADMIN 裁剪 `specJson`/`inputSchema`；工具按 `X-Tenant-Id` 动态装配、绝不跨租户泄漏。
- **外部画布 JSON 导入**：管理员在定义页用 `POST /api/workflow/definitions/import-canvas` 把外部画布导出的 CanvasGraph JSON **纯转换**为 specJson（不落库），返回 `specJson` + `warnings` + `suggestedInputSchema`，三者都要人工复核。未知字段宽容（与源系统 `@JsonIgnoreProperties(ignoreUnknown=true)` 对齐），但 `canvasJson` 限 1,048,576 字符；classifier（模型分类）无等价节点，降级为 template 占位并强警告「必须人工改写为 condition」，审批角色的 `approverGroup` 产出空占位需填本租户真实分组 ID。⚠️ **建议 inputSchema 是运行期可达的前提**：CompanyRag 无 `currentInput` 内置键。转换器扫描**转换后 config 里运行期真正取值的 `{{input.X}}` 引用**（`{{currentInput.X}}` 重写、start 字段未声明 params、input 节点 outputKey、end 裸 `outputVariable` 四种形态），按各节点 handler 的渲染键白名单收窄——`start.params`、`textprocess.inputTemplate`、`merge.sources` 等仅供人工迁移的字段不补成必填；连同 start.params 汇总成建议 schema 并全部声明为必填——若删掉其中任何被引用字段，validator 看不出问题但运行期恒取空串；点分引用 `{{input.a.b}}` 的 head 声明为 `object`（运行期要求它是 Map/List）、warnings 保留完整路径，已声明为 string 的 start 入参会自动升级并告警；只扫 config 不扫 label（避免文案假阳性）、required 去重；占位符字符集与运行期解析器同源，形态像引用但不会解析的串（含 `$`/中文/未闭合）只告警不补 schema。`headersTemplate` 按行解析成 Map（`HttpNodeHandler` 只认 Map，空白视为无请求头），`topK` 数字串归一为数值。
- **两道人工门（防不同的事，都会触发）**：① 工具审批门——`WorkflowTool.requiresApproval()=true`，拦「LLM 自主选了流程」这一步（需 `AGENT_APPROVAL_ENABLED=true`）；② 图内 `interrupt` 节点——拦流程中段，产生的审批单落 `workflow_approval_task` 且 `document_id` 为空，在审批中心「流程审批」Tab 处理。
- **⚠️ 中断语义（一期取舍，S7）**：Agent 调工作流遇到图内 interrupt **不阻塞等待**，立即返回说明文本（含「等待审批」与实例 ID），审批通过后结果经 `WorkflowCompletedEvent` **自动回写发起人会话**——不是界面卡住，也不需要再问一次 Agent。
- **condition 沙箱红线（fail-closed）**：DSL condition 表达式的 `T(...)`/`new`/`@bean` 属沙箱拒绝，命中即**终止实例（FAILED）并记 error 日志**，不静默走 else 分支——防止恶意 DSL 用求值异常探测沙箱；普通求值失败（如变量缺失）仍按 false 继续。
- **http 节点 SSRF 防线**：目标 host 必须在 `app.workflow.http-allowed-hosts` 白名单内（空 = 拒绝一切），关重定向、限 http/https。
- **实现路径**：`company-rag-web/.../workflow/`（`WorkflowTool`·`WorkflowToolSource`·`SessionWorkflowResultListener`）+ `company-rag-workflow/.../dsl/`（编译器与 handler）；spec `2026-10-27-agent-selectable-workflow-design.md`。

#### 📖 审批中心使用说明（三个 Tab）

页面 `http://localhost:8080/approval-center`，首页「🛂 审批中心」按钮新窗口打开。Tab 标签在**有待办时**会显示条数（如「📋 流程审批（2）」），且进页面就预拉一次审批数据，不必先点进 Tab 才知道有没有单。

**Tab 1「工具审批」（全部角色可见）**
1. 前提：`AGENT_APPROVAL_ENABLED=true`，否则不会有单进来（工具直接执行）。
2. 列表出现 PENDING 单（含工具名与参数快照）→ 点「批准」`POST /api/tool-approval/{id}/approve` 唤醒等待线程继续执行；点「拒绝」`POST .../deny`（可填 reason）则把拒绝文案回给 LLM。
3. 没人点会怎样：同步等待上限 `AGENT_APPROVAL_TIMEOUT`（默认 120s）后自动转 DENIED；会话已断开残留的 PENDING 由后台 `ToolApprovalConverger` 收敛。该上限必须显著小于流式空闲超时 `rag.agent.stream.idle-timeout-seconds`（默认 180s）：待审批期间 SSE 不产出帧，若审批等得更久，流会先被判 hang 而降级为 ERROR，此后即使点批准也没有等待线程可续跑，工具结果回不到那次回答。
4. 重复点不会出错：状态更新是 `WHERE id=? AND status=PENDING` 的原子条件更新，天然幂等。

**Tab 2「发布审批」（仅 admin / manager 可见）**
1. ⚠️ **可见性坑**：该 Tab 与 Tab 3 的前端条件都是 `role === 'admin' || role === 'manager'`。当前账号体系只有 admin/user/viewer 三种角色（`manager` 只存在于流程定义的 `approverRole` 声明里，不是账号角色），所以**普通用户看不到这两个 Tab**，审批请用 admin 账号。
2. 前提：`PUBLISH_APPROVAL_ENABLED=true`。免审模式下文档不会进入待审批。
3. 待办列表来自 `GET /api/approvals`，前端按 `documentId != null` 才归入本 Tab（其余进 Tab 3）；文件名靠 `/api/document/list` 按 `documentId` 补齐。
4. 决策：
   - 「通过」→ 流程 resume，置 `PUBLISHING` 并异步投递向量化，向量化成功后变 `PUBLISHED`（**不是点完就立刻可用**，大文档要等向量化跑完）。
   - 「拒绝」（填理由，落 `decision_reason`）→ 文档置 `REJECTED`。
   - 「重试 resume」→ 用于「已通过但流程没往下走」的场景（如审批时向量化投递异常）；注意 `decision` 默认 false 是 fail-closed。
5. 超时：PENDING 超过 `publish.approval.timeout-hours`（默认 24h）由 `WorkflowReconcileJob` 每小时对账，连同流程实例置 `EXPIRED`，需重新送审。
6. 「审批历史」需 admin，可看历次决策与拒绝理由。

**Tab 3「流程审批」（仅 admin / manager 可见）**
1. 收的是 DSL 图内 `interrupt` 人工门产生的单，即 `GET /api/approvals` 里 `documentId == null` 的那部分（如「预算申请工作流」的 `gate_1`）。Tab 2 与 Tab 3 共用**同一次**请求结果做分流，不额外打接口。
2. 列：单号 / 流程 / 中断节点 / 审批角色 / 申请内容 / 创建时间 / 操作。「流程」列名靠 `instanceId → /api/workflow/{id} 拿 graphId → /api/workflow/definitions 拿 name` 两级缓存解析，解析不到时退回显示原始 graphId。「申请内容」是从 `payload_json` 里正则提取 `topic` 做的摘要，提不到时降级显示中断节点名。
3. 点单号开详情弹窗：实例状态（`RUNNING`·`INTERRUPTED`·…）、中断节点、完整申请摘要，弹窗内也可直接决策。
4. 决策：「通过」→ `POST /api/approvals/{id}/approve`，流程从中断节点继续跑，跑完经 `WorkflowCompletedEvent` 自动回写发起人会话；「拒绝」→ `POST /api/approvals/{id}/reject?reason=`，**理由必填**（前端拦截空值），流程按「不通过」收尾并同样回写会话。
5. 「重试 resume」同 Tab 2，用于「已决策但流程没往下走」；`decision` 默认 `false` 是 fail-closed。
6. 超时同样由 `WorkflowReconcileJob` 按 `publish.approval.timeout-hours`（默认 24h）收敛为 `EXPIRED`——注意该超时参数名字带 `publish`，但**同时作用于文档发布单和通用流程单**，目前没有独立的流程超时配置。

> **前端改动生效方式**：`thymeleaf.cache: false`，模板改动只需同步到 `target/classes`（`mvn -pl company-rag-web process-resources`）即可被运行中的服务加载，**不必重启**。

#### ⚠️ 工作流遗留风险（已知、未修）

> **已闭合**：原 #6「工作流定义接口只要求已登录」已修复——写端点（create/update/toggle/delete/import-canvas）均为 `hasRole('ADMIN')`；list/detail 保持 `isAuthenticated()` 供审批中心展示流程名，但按角色裁剪返回体（非 ADMIN 不见 DSL 与工具入参 Schema）；页面路由 `/workflow-definitions` 必须 permitAll（顶级导航带不出 Authorization header，加方法级 ADMIN 校验会让管理员本人拿到 403 JSON），改由页面挂载时按 `localStorage.role` 拦截，管理后台与首页按钮也仅 admin 可见（体验层，不替代服务端鉴权）。契约见 `.gientech/harness/api-contracts.md`「工作流定义」章节。

| # | 风险 | 现状与影响 |
|---|------|-----------|
| 1 | **审批角色与账号体系脱节**（最需处理） | 流程定义里 `interrupt` 节点的 `approverRole` 是自由字符串（如 `finance_manager`、`manager`），而账号 `authorities` 只有 `ROLE_admin/user/viewer`。`WorkflowApprovalService` 的角色校验是 fail-closed：`当前角色 != task.approverRole && 当前角色 != ADMIN` → 403。结果**只有 admin 能审批所有流程单**，非 admin 即使被定义为审批人也过不了；反之 admin 又能越过角色限制批别人的单。修法二选一：把工作流定义的 `approverRole` 改成已有账号角色，或补建对应角色/账号并打通 `authorities`。 |
| 2 | 审批人角色不来自账号 authorities | 见 `WorkflowApprovalController#history` 注释：图 `nodeRoles` 声明的 `manager` 与用户角色是两套命名空间，故历史接口只按 `hasRole('ADMIN')` 收紧，无法按业务审批人放行。 |
| 3 | `GET /api/approvals` 无类型过滤 | 返回裸数组、无分页、无 `documentId` 过滤参数，两类业务单混在一起由前端分流。单量增长后前端要拉全量待办；如需按类型查询得改接口。 |
| 4 | 流程单超时参数复用 `publish.approval.timeout-hours` | 语义上属文档发布审批，却同时兜底通用流程单；改这个值会同时影响两类业务，目前没有独立开关。 |
| 5 | `resume-retry` 的 `decision` 默认 `false` | 刻意 fail-closed（宁可让审批人多点一次「通过」，也不因重试把拒绝翻成通过）。前端已按此语义传参，改动时不要顺手改成 `true`。 |

### 🛂 工具审批门（Agent 高危工具人工确认）
- **能力**：Agent 强制调用某些高危工具前，落一条 PENDING 审批单并同步阻塞等待，人工 approve 才继续执行、deny 则返回拒绝文案给 LLM
- **判定规则**：总开关关闭时全部工具直接执行（向后兼容、主链路零变化）；开启后 = **高危兜底集** 或 工具自身的 `requiresApproval()`
  - 高危兜底集默认含 `execute`（`ExecuteTool`），即使工具未声明 `requiresApproval` 也被强制拦截
  - 工具声明 `requiresApproval()=true` 也可被识别，见 `AgentTool` 接口
- **并发安全**：`approve`/`deny` 采用「原子条件更新」(`UPDATE ... WHERE id=? AND status=PENDING`)，以影响行数判定成败，天然幂等、杜绝并发覆盖
- **超时兜底**：同步等待超时自动转 DENIED（`agent.approval.timeout-seconds`），并有后台收敛器 `ToolApprovalConverger` 兜底清理会话外残留 PENDING 单
- **租户隔离**：审批单落每租户 Schema（RLS 行级安全），接口按 `X-Tenant-Id` 头隔离当前租户
- **配置**（`application.yml` / `.env`）：

```bash
AGENT_APPROVAL_ENABLED=false            # 总开关（默认关，开启才走审批门）
AGENT_APPROVAL_TIMEOUT=120              # 同步等待人工审批上限（秒），超时转 DENIED；须小于流式空闲超时 180
AGENT_APPROVAL_POLL_INTERVAL=2000        # 等待期间轮询 DB 状态间隔（毫秒）
AGENT_APPROVAL_HIGH_RISK_TOOLS=execute  # 高危兜底集（逗号分隔工具名）
```

- **使用步骤**：将 `AGENT_APPROVAL_ENABLED` 设为 `true` 重启应用 → Agent 命中 `execute` 等工具时自动落单阻塞 → 管理员在审批中心 `http://localhost:8080/approval-center` 的「工具审批」Tab 查看待审批列表并 approve / deny
- **API**（`/api/tool-approval`）：
  - `GET /api/tool-approval/pending`：当前租户待审批列表（含参数快照）
  - `POST /api/tool-approval/{id}/approve`：批准，唤醒等待线程继续执行
  - `POST /api/tool-approval/{id}/deny`（body 可选 reason）：拒绝，返回拒绝文案
- **实现路径**：Superpowers 工作流，代码见 `company-rag-agent/.../approve/`（`ToolApprovalService` / `ToolApprovalConverger`），审批页见 `approval-center.html` 的「工具审批」Tab

### 🛰️ Agent 流式输出与执行轨迹（Stream & Trace）
- **能力**：为 Agent 主链路补上「边生成边推送」的流式增量输出，并提供「推理段 / 工具段 / 技能段」分层的实时执行轨迹，以 SSE 端点对外暴露；不引入新框架，不改动既有阻塞端点。
- **底层原理**：ReactAgent 自身不暴露 `stream()`，但其基础层 `CompiledGraph` 提供 `stream(inputs, RunnableConfig)` 返回 `Flux<NodeOutput>`——**模型 token 增量 / 工具调用起止 / 技能钩子事件，框架底层本来就在发**，只是阻塞实现用 `call()` 全部吞掉了。流式实现即消费这些事件（`StreamingExecutor` 的池任务内 `getCompiledGraph().stream(...)` + `NodeOutputMapper` 映射），当前配置下 `stream()` 全程同步同线程执行，`TenantContext` / `ToolCallRecorder` 两个 ThreadLocal 在线程内全程有效。
- **事件契约**（SSE `POST /api/chat/stream`）：`TOOL_START`(`toolName`) → `TOOL_END`(`toolName,durationMs`) 与 `ANSWER_DELTA`(`text`) 交错 → 终帧 `DONE`。`TOOL_END.durationMs` 由 `StreamingAgentExecutor` 池任务内局部 `Map<String, Deque<Long>>` 做 FIFO 配对计时补全（同名工具并行调用不可用单值 Map，会互相覆盖 key）；`NodeOutputMapper` 为全项目唯一耦合 graph 框架类型（`NodeOutput`/`StreamingOutput`/`OutputType`）的类，且**必须无状态**（跨帧配对状态一律放调用方池任务内局部变量，防并发请求串号）。
- **工具轨迹**：框架不发独立的「工具开始」帧，`TOOL_START` 由 `AGENT_MODEL_FINISHED` 帧的 `AssistantMessage.getToolCalls()` 补发；`TOOL_END` 从 `ToolResponseMessage.getResponses().name()` 取真实工具名（不应从 node 名截取——ReactAgent 工具节点名恰等于常量 `AGENT_TOOL_NAME`、无后缀）；skill 钩子节点（`AGENT_HOOK_*`）绝不可误判为工具。工具名无法解析时整帧跳过，不下发空串。
- **落库与评估语义**（宁缺不残）：`saveConversation` 与在线评估**只在收到 `DONE` 时触发**（controller 侧 `doOnNext`）；客户端在 `DONE` 前断开 → 不落库、不评估，避免半截答案污染会话记忆与评估统计。轨迹随最终结果落 `rag_session.context` 列，历史会话可回看执行过程，**不新增列、不改表结构**。
- **线程模型与取消**：流式专用线程池（复用 `rag.agent.executor.*` 参数，与阻塞超时池**分离**，长期占用含审批等待也不互相饿死）；池满/熔断打开等**建流前**失败由方法体内同步抛出 → controller 转 `R.fail` 标准响应（不建半开 SSE，守统一响应惯例），不依赖 `subscribeOn`（否则池拒绝发生在订阅后才无法降级）。客户端断线：`doOnCancel` 置 `cancelled` 标志，池任务每次事件先检查、为真即终止且**不发 DONE**，`finally` 中 `recorder.clearRecords()` + `TenantContext.clear()` 防线程池串扰。
- **熔断（建流入口手动门控）**：流式入口用 `circuitBreakerRegistry.circuitBreaker("rag-agent")` 手动 `tryAcquirePermission()`，熔断打开即抛 `CallNotPermittedException` → `R.fail`；建流成功立即 `onSuccess` 归还许可（不等流结束，防 HALF_OPEN 探测名额被长流占满）。统计口径为「建流阶段成败率」，**不衡量流内失败率**（流内失败已优雅降级为 `ERROR` 事件，且 `onErrorResume` 会令流以 `onComplete` 正常终止，挂回调记账会被静默记成成功），流内失败走独立计数器 `rag.agent.stream.error`。
- **配置**（`rag.agent.stream.*`，基段 `application.yml` 显式写出）：`enabled`（当前基段为 `true`；置 `false` 时端点命中返回 `R.fail(503)` 而非 404）；`idle-timeout-seconds`（当前基段为 `180`，相邻事件最大间隔，超时推 `ERROR` 并正常结束；真机 6 轮工具任务曾撞过 60s，故从 60 上调）；整体上限复用 `rag.agent.executor.timeout-minutes`。
- **API**：`POST /api/chat/stream`（SSE，成功 `Flux<AgentStreamEvent>` → `text/event-stream`；失败返回 `R<T>` JSON；不声明 `produces`，由返回类型走 `ReactiveTypeHandler` 自动识别）。前端 `index.html` 以 `fetch` + `getReader` 接入（原生 `EventSource` 不支持 POST 与自定义 `Authorization`/`X-Tenant-Id` 头），渲染工具轨迹卡片并支持 DONE 后服务端断连不误报网络错误。
- **实现路径**：Superpowers 工作流，spec 见 `docs/superpowers/specs/2026-10-01-agent-stream-and-trace-design.md` v1.1，代码见 `company-rag-agent/.../stream/`（`AgentStreamEvent` / `AgentStreamEventType` / `NodeOutputMapper`）、`company-rag-agent/.../executor/StreamingAgentExecutor.java`、`ChatController#postChatStream`；测试见 `NodeOutputMapperTest` / `StreamingAgentExecutorStreamTest` / `ChatControllerStreamTest`

## 技术栈

| 组件 | 技术选型 |
|------|---------|
| 框架 | Spring Boot 3.4 + Spring AI 1.1（OpenAI 兼容 + Spring AI Alibaba Graph） |
| 数据库 | PostgreSQL 16 + PGVector |
| 缓存 | Redis (Redisson) |
| ORM | MyBatis-Plus 3.5 |
| AI模型 | Chat: 通义千问 qwen-max（默认，OpenAI 兼容）／Embedding: 硅基流动（默认，可独立替换）／Rerank: 硅基流动 BAAI/bge-reranker-v2-m3（默认，零Token成本） |
| 文档解析 | Apache Tika |
| 熔断限流 | Resilience4j |
| 可观测性 | Micrometer + Prometheus + Grafana |
| 前端 | Vue3 + Element Plus (CDN嵌入) |
| 部署 | Docker Compose |

## 快速开始

### 前置条件
- JDK 17+
- Maven 3.6+
- Docker & Docker Compose
- 模型 API Key（OpenAI 兼容：Chat 默认通义千问 DashScope，Embedding 默认硅基流动 SiliconFlow，二者可独立替换为任意兼容服务）

### 1. 启动基础设施

```bash
# 启动 PostgreSQL (PGVector) + Redis
docker compose --profile stack up -d postgres redis
```

> 内置 `postgres` / `redis` 挂在 profile `stack` 下、**默认不启动**，它们会占用宿主机 5432 / 6379。
> 若本机已有 pgvector / redis 在跑（如复用 dify 的容器），**跳过本步骤**，直接按下方
> 「Docker Compose 完整部署」用外部网络接入现有实例，否则会报 `port is already allocated`。

### 2. 配置环境变量

复制 `.env.example` 为 `.env` 并配置以下必需变量：

```bash
# 1. 复制模板
copy .env.example .env    # Windows
cp .env.example .env      # Linux/Mac

# 2. 编辑 .env 文件，配置以下必需变量：

# 【必须配置】JWT Token 密钥（生产环境必须设置强随机密钥）
# 生成方法：openssl rand -base64 32
# 
# 重要说明：
#   - JWT_SECRET 不是登录密码，而是用于签名和验证 JWT Token 的密钥
#   - 登录密码：存储在数据库中，用户注册/修改时设置
#   - JWT_SECRET：服务端持有，登录成功后生成 Token 时签名，每次请求时验证 Token 真伪
#   - 开发环境：可以固定使用一个随机密钥（生成一次后记录到 .env，开发期间不变）
#   - 生产环境：必须使用强随机密钥，定期轮换
#   - 修改 JWT_SECRET 后：之前颁发的 Token 会失效，用户需要重新登录
#   - 安全警告：切勿使用示例密钥（如 your_jwt_secret、this-is-a-secret 等），否则应用拒绝启动
JWT_SECRET=your_jwt_secret_key_here

# 【必须配置】DashScope API Key（通义千问）
DASHSCOPE_API_KEY=sk-your-api-key

# 【可选】SiliconFlow API Key（用于 Embedding 和 Rerank）
SILICONFLOW_API_KEY=sk-your-siliconflow-key

# 【必须配置】数据库密码（生产环境必须设置强密码）
POSTGRES_PASSWORD=your_strong_database_password

# 【必须配置】Grafana 管理员密码（生产环境必须修改）
GRAFANA_ADMIN_PASSWORD=your_grafana_admin_password

# 【可选】代码搜索根目录（默认使用项目根目录）
# CODE_SEARCH_SRC_BASE=/path/to/your/source/code
```

**功能开关类环境变量（都有默认值，按需覆盖）：**

| 环境变量 | 配置键 | 默认 | 关掉后的表现 |
|----------|--------|------|--------------|
| `RAG_EVAL_ENABLED` | `rag.eval.enabled` | `true` | `/api/eval/**` 全部 404，评估页不可用（评估能力的装配总开关） |
| `RAG_EVAL_ONLINE_ENABLED` | `rag.eval.online-enabled` | `false` | 对话后不再自动产生 `source=online` 评估记录（手动评估不受影响） |
| `RAG_EVAL_LOCK_TIMEOUT_MS` | `rag.eval.regression-lock-timeout-ms` | `30000` | 同租户并发回归的等锁时长，超时返回 409 |
| `RAG_EVAL_DATASET_LIMIT_MAX` | `rag.eval.dataset-limit-max` | `200` | 单次抽取/回归的样本条数上限 |
| `RAG_EVAL_HISTORY_PAGE_MAX` | `rag.eval.history-page-max` | `200` | 回归历史每页上限 |
| `RAG_EVAL_GATE_ENABLED` | `rag.eval.regression-gate-enabled` | `false` | 回归门控（当前为占位开关，未接入拦截逻辑） |
| `AGENT_APPROVAL_ENABLED` | `agent.approval.enabled` | `false` | Agent 高危工具不再落审批单、直接执行 |
| `PUBLISH_APPROVAL_ENABLED` | `publish.approval.enabled` | `false` | 文档免审全流程（上传即走完前置段 + 向量化 + 生效） |
| `PUBLISHING_SELF_HEALING_ENABLED` | `document.pipeline.self-healing.enabled` | `true` | 关闭「生效中」卡死文档的周期自愈重投 |
| `SERVER_PORT` | `server.port` | `8080` | 应用监听端口（改了要同步换上面所有访问地址） |

> `rag.eval.rule-version` 无环境变量占位，需在配置文件里显式给值；`rag.eval.enabled=true` 时该键缺失会导致**启动失败**（`rule_version` 是快照非空列，装配期即暴露）。

**重要提示**：
- `JWT_SECRET` 未配置或使用默认值会导致应用拒绝启动（安全保护机制）
- 数据库密码、Grafana 密码在生产环境必须使用强密码
- 所有密钥建议使用密码管理器生成和存储

### 3. 编译运行

```bash
# 编译
mvn clean package -DskipTests

# 运行
java -jar company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar
```

### 4. 访问系统

| 地址 | 说明 |
|------|------|
| http://localhost:8080 | 知识库首页（对话主界面，需登录） |
| http://localhost:8080/login | 登录页 |
| http://localhost:8080/documents | 文档管理（列表 / 送审发布 / 下架 / 删除） |
| http://localhost:8080/eval | 回答评估（手动评估、结果列表、回归闭环） |
| http://localhost:8080/approval-center | 审批中心（「工具审批」+「发布审批」+「流程审批」三个 Tab） |
| http://localhost:8080/admin | 管理后台占位页（需 admin 权限，**当前为静态壳**，见下方说明） |
| http://localhost:8080/audit-log.html | 审计日志查询（需 admin 权限） |
| http://localhost:8080/mcp-status | MCP 服务器连接状态（需 admin 权限） |
| http://localhost:8080/workflow-definitions | 工作流定义（租户级 JSON DSL 维护；管理后台 `admin.html` 有入口，仅 admin 可见） |
| http://localhost:9090 | Prometheus |
| http://localhost:3000 | Grafana (admin/admin) |

> 端口以 `server.port`（环境变量 `SERVER_PORT`）为准，默认 8080；若启动时改过端口，把上表端口一并替换。

#### 首页导航与角色可见性

首页顶栏（`index.html`）分两类按钮：

**页内 Tab（切换主视图，不跳页）**

| 按钮 | 可见角色 | 内容 |
|------|----------|------|
| 💬 对话 | 全部 | 主对话界面；「⚙️ 设置」可切聊天模式（智能自动 / 仅查文档 / Agent 模式），「📊 实时指标」看即时埋点 |
| 🏢 租户 | 全部（创建表单与删除仅 admin） | 租户列表 / 创建 / 删除 / 详情 / 「选择」切换当前租户，接口 `/api/tenant`（无编辑入口） |
| 👤 用户 | 仅 admin | 用户 CRUD、角色与多租户关联、按角色/租户/状态/用户名筛选，接口 `/api/user` |
| 📤 上传文件 | admin / user（viewer 不可见） | 上传文档进 ETL 管道 |

**跳转按钮**

| 按钮 | 跳转 | 可见角色 | 说明 |
|------|------|----------|------|
| 🛂 审批中心 | `/approval-center` | 全部 | **新窗口**打开，便于边聊边关注审批 |
| 📊 评估 | `/eval` | 全部 | viewer 进入后只能看结果与统计，不能手动评估/跑回归 |
| 📋 日志 | `/audit-log.html` | 仅 admin | 审计日志查询 |
| 🌐 | `/mcp-status` | 仅 admin | MCP 客户端连接状态、工具数与最近探活结果 |
| 🚪 登出 | `/login` | 全部 | 清本地 token 并跳登录页 |

> ⚠️ 按钮可见性只是前端体验层，**不是安全边界**；后端每个接口各自有 `@PreAuthorize` 与租户校验，直接输 URL 无法绕过权限。

> ⚠️ **关于 `/admin`**：该页是**只读概览页**——文档总数、切分块数来自 `/api/document/list`（块数为 `chunkCount` 求和），租户数来自 `/api/tenant/list`，加载失败时显示「—」而不是演示数字。「查询次数」因暂无同口径接口，已从页面移除。此前的「系统配置」卡片（向量维度 / 切分策略 / Top-K / Rerank）已删除：它不请求任何后端接口、保存只弹提示，保留会让管理员误以为改了配置。这些参数以 `application.yml` 为准。真正的用户与租户管理在**首页的「👤 用户」「🏢 租户」Tab**，不在 `/admin`。

### 5. 登录认证

系统使用 JWT（JSON Web Token）无状态认证。所有 API 请求需要在 Header 中携带 Token。

#### JWT 工作原理

```
用户登录 → 验证用户名/密码 → 生成 JWT Token（用 JWT_SECRET 签名）
                          ↓
后续请求 → 携带 Token → 验证签名（用 JWT_SECRET） → 解析用户信息
```

**关键概念：**
- **登录密码**：存储在数据库中，用户注册/修改时设置
- **JWT_SECRET**：服务端持有的密钥，用于：
  - 登录成功后生成 Token 时签名
  - 每次请求时验证 Token 的真伪
- **Token 有效期**：默认 2 小时（7200 秒），过期后需要重新登录或刷新

**重要提示：**
- ⚠️ **JWT_SECRET 不是登录密码**，不要与用户账号密码混淆
- ⚠️ **修改 JWT_SECRET 后**：之前颁发的所有 Token 会失效，用户需要重新登录
- ✅ **开发环境**：可以固定使用一个随机密钥（生成一次后记录到 .env，开发期间保持不变）
- ✅ **生产环境**：必须使用强随机密钥，建议定期轮换（轮换后用户需要重新登录）

#### 5.0 首次部署说明

> ⚠️ **`company-rag-bootstrap/src/main/resources/db/migration/V*.sql` 全部不会被执行**。本项目**已彻底移除 Flyway**：`flyway-core` / `flyway-database-postgresql` 依赖、`spring.flyway.*` 配置、启动类的 `exclude = FlywayAutoConfiguration.class` 三者一并清理，`application.yml` 里也不再有任何 flyway 键。这些 V0~V4 脚本**仅作历史存档**，`flyway_schema_history` 在存量环境根本不存在（Flyway 从未执行过），不能用它判断初始化是否完成。

**真实的初始化分两条路径：**

| 时机 | 执行者 | 负责内容 |
|------|--------|----------|
| PostgreSQL **容器首次启动** | `sql/init.sql`（docker-compose 挂到 `/docker-entrypoint-initdb.d/`；K8s 用 `k8s/initdb-configmap.yaml`） | 仅 `public` 层：扩展、平台表（`sys_user` / `sys_tenant` / `sys_user_tenant_rel` / `audit_log` 等）、RLS 函数、`company_rag_app` 角色，以及种子管理员与默认租户（`tenant_code='default'`，**故意不预设 `schema_name`**）。租户 schema 与业务表**不在**此脚本内（第 83~263 行是注释块） |
| **应用每次启动** | `tenantSchemaInitializer` → `TenantServiceImpl.createTenantSchema()` | 对 `schema_name` 为空的租户建 schema + 全部业务表 + 索引 + RLS + GRANT + 全文检索，并回写 `schema_name` |
| **应用每次启动** | `SchemaMigrationConfig` 的各 `ApplicationRunner`（幂等，逐租户 Schema 执行） | 后续增量：`rag_session.feedback` 列、`answer_eval_result`、`tool_approval_request`、`document_pipeline_state`、`eval_regression_report`、`vector_store` 关 RLS、workflow 两表、`publish_status` 回填等（**兜底**，生产非属主连接下 DDL 会降级为 warn，需 DBA 手工补） |

**种子账号（`sql/init.sql`，BCrypt 存储）：** `admin` / `admin123`，同时默认关联租户 1。

**验证初始化完成：**
```bash
# 验证 admin 账号创建成功
psql -U postgres -d company_rag -c "SELECT username, role FROM sys_user WHERE username='admin';"

# 验证默认租户及其 schema
psql -U postgres -d company_rag -c "SELECT id, tenant_code, schema_name FROM sys_tenant;"
```

> ⚠️ 租户 Schema 名**不是** `tenant_<id>` 这种可推算格式（例如实际出现过 `tenant_concurrent_test_2`）。跨租户排查前必须先 `SELECT id, schema_name FROM public.sys_tenant` 反查真实 Schema 名。

**`sql/init.sql` 会创建：**
- ✅ 平台级超级管理员账号：`admin` / 密码：`admin123`
- ✅ 默认租户：`tenant_code='default'`（租户名称：默认租户），`schema_name` **故意留空**
- ✅ admin 与默认租户的关联关系（`sys_user_tenant_rel`）

**应用启动后会创建（不是 init.sql）：**
- ✅ 默认租户的 schema（`tenant_default`）和业务表（`vector_store`、`doc_chunk`、`rag_document`、`rag_session`、`rag_session_meta` 等）

**重要提示：**
- ⚠️ 首次登录后请立即修改 admin 密码
- 📋 默认租户供 admin 首次登录使用，后续可通过租户管理创建其他租户
- 🔒 admin 账号是平台级超级管理员，关联所有创建的租户
- 🚫 不要指望通过 `application.yml` 触发任何自动迁移：Flyway 依赖与配置已移除，结构变更只有 `SchemaMigrationConfig`（启动兜底）与 `sql/migrations/V*.sql`（DBA 手工）两条路径

---

#### 5.0.1 手动执行迁移脚本（`sql/migrations/V*.sql`）

> **所有 V1~V8 迁移都需要人工执行**，没有任何机制会自动跑它们。清单、执行顺序、前置条件与回滚见 `sql/migrations/README.md`。
> 其中 V1~V7 必须在**应用首次启动之前**执行，V8（转移租户表属主）必须在**应用首启之后**执行一次。

**为何本项目不使用 Flyway？**

Flyway 是成熟可靠的数据库迁移工具，本项目弃用属于**针对多租户架构的工程取舍**，主要原因如下：

1. **多租户场景 Flyway 覆盖不到**：每个租户一个 schema（`tenant_*`），迁移须用 `DO $$ ... plpgsql` 循环动态 `EXECUTE format(...)` 遍历所有 schema。Flyway 的迁移模型是"对整个数据库跑一次固定脚本"，对"动态遍历 N 个 schema"这类操作是弱项——它只记录一次成功，无法细粒度感知每个 schema 的执行状态。
2. **幂等 vs 版本绑定冲突**：本项目迁移脚本（如 V4）用 `CREATE TABLE IF NOT EXISTS / DROP IF EXISTS / ADD COLUMN IF NOT EXISTS` 实现幂等、可重复执行；而 Flyway 的版本机制是"已记录即跳过、改动须新增版本"，与"脚本可安全重跑"的思路不匹配。
3. **运维侧可控性**：手动执行便于 DBA 在 psql/DBeaver 中先备份、再审查、再执行，尤其对 V4 这类含存量去重/回填（有破坏性操作）的脚本，可显著降低误操作风险。
4. **历史包袱**：存档目录 `db/migration/` 与 `sql/migrations/` 曾同时存在**同版本号不同内容**的 V4 脚本，一旦启用 Flyway 会立刻报 `more than one migration with version 4`；而 `flyway_schema_history` 从未生成，说明该通道在本项目从未真正生效。

> 若日后确实需要纳管迁移，前置条件是：先清理 `db/migration/` 存档目录消除版本冲突，再以 superuser 建立 `flyway_schema_history` 基线，并确认租户 schema 的动态遍历逻辑仍留在 `SchemaMigrationConfig` 而非交给 Flyway。

**V4 脚本作用**（作用于每个租户 schema，脚本内已做幂等，可重复执行）：
- 1️⃣ 新建 `document_pipeline_state` 任务状态表（支撑异步分步 ETL 管线）+ RLS 策略
- 2️⃣ 为 `doc_chunk` 增加 `(document_id, chunk_index)` 唯一约束（幂等切分）
- 3️⃣ 为 `vector_store` 增加 `chunk_id` 列 + 部分唯一索引（幂等向量化）

**执行前必须先备份**（脚本含存量 `doc_chunk` 去重与 `vector_store` 回填，破坏存量不可恢复）：

**Linux/macOS：**
```bash
# 1. 备份存量库（容器方式）
docker exec -e PGPASSWORD='<POSTGRES_PASSWORD>' docker-pgvector-1 \
  pg_dump -U postgres -d company_rag -Fc -f /tmp/company_rag_backup.dump
# 备份文件留在容器内 /tmp/company_rag_backup.dump，验证后可删除

# 2. 执行 V4 迁移
docker exec -i docker-pgvector-1 psql -U postgres -d company_rag \
  < sql/migrations/V4__rag_etl_pipeline.sql
```

**Windows PowerShell：**
```powershell
# 1. 备份存量库（容器方式）
docker exec -e PGPASSWORD='<POSTGRES_PASSWORD>' docker-pgvector-1 `
  pg_dump -U postgres -d company_rag -Fc -f /tmp/company_rag_backup.dump

# 2. 执行 V4 迁移
Get-Content -Raw sql/migrations/V4__rag_etl_pipeline.sql |
  docker exec -i docker-pgvector-1 psql -U postgres -d company_rag
```

**验证迁移结果**（确认每个租户 schema 都已建好）：
```bash
docker exec docker-pgvector-1 psql -U postgres -d company_rag -c \
  "SELECT schemaname, tablename FROM pg_tables WHERE tablename = 'document_pipeline_state' ORDER BY 1;"

docker exec docker-pgvector-1 psql -U postgres -d company_rag -c \
  "SELECT schemaname, conname FROM pg_constraint c JOIN pg_class t ON t.oid=c.conrelid JOIN pg_namespace n ON n.oid=t.relnamespace WHERE c.conname='uq_doc_chunk_doc_idx' ORDER BY 1;"

docker exec docker-pgvector-1 psql -U postgres -d company_rag -c \
  "SELECT schemaname, indexname FROM pg_indexes WHERE indexname='uq_vector_store_chunk' ORDER BY 1;"
```

> 说明：`<POSTGRES_PASSWORD>` 为 `.env` 中的 `POSTGRES_PASSWORD`。若在宿主机装有 psql，亦可用 `psql -U postgres -d company_rag -f sql/migrations/V4__rag_etl_pipeline.sql` 直接执行；确认无误后可删除容器内备份 `docker exec docker-pgvector-1 rm -f /tmp/company_rag_backup.dump`。

#### 5.0.2 手动执行 V5 / V6 迁移（文档发布审批接入工作流）

> 与 V4 相同，V5/V6/V7 也需人工执行（或纳入 `SchemaMigrationConfig` 兜底），详见 `sql/migrations/README.md`。

- **V5 `document_publish_approval.sql`**：为每个租户 schema 的 `rag_document` 增加 `publish_status` 列（六态：NONE / PENDING_APPROVAL / PUBLISHING / PUBLISHED / REJECTED / EXPIRED，默认 NONE），承载文档发布审批状态机；与既有 `status`（ETL 进度）语义解耦，用 `ADD COLUMN IF NOT EXISTS` 保持幂等。
- **V6 `document_approval_readability.sql`**：为每个租户 schema 兜底创建工作流两表 `workflow_instance` / `workflow_approval_task`（含 checkpoint 相关表），为审批单补 `decision_reason` / `document_id` 列，创建「同一文档只允许一张待审批单」的部分唯一索引，配置 RLS 与授权，并把「已向量化但仍 NONE」的历史数据回填为 PUBLISHED。
- **自动生效 vs 需 DBA 兜底**：应用启动 runner（`SchemaMigrationConfig.migrateWorkflowTables` / `migratePublishStatusBackfill`）会自动建这两块结构；但生产以非属主 `company_rag_app` 启动时 DDL 会因 `must be owner` 被降级为告警而不落地，**因此生产环境必须由 DBA 以 superuser 手动执行 `sql/migrations/V5__document_publish_approval.sql` 与 `V6__document_approval_readability.sql`**。

---

#### 5.1 前端登录流程（推荐）

1. **访问登录页**：浏览器打开 `http://localhost:8080/login`
2. **输入凭据**：填写用户名和密码，点击登录
3. **自动存储**：登录成功后，前端自动将以下信息存储到 `localStorage`：
   - `token`：JWT Token（用于 API 认证）
   - `refreshToken`：刷新令牌（Token 过期后刷新）
   - `userId`：用户 ID
   - `tenantIds`：用户可访问的租户 ID 列表（数组）
   - `currentTenantId`：当前选中的租户 ID
   - `role`：用户角色（`admin` / `user` / `viewer`）
   - `displayName`：用户显示名称
4. **自动跳转**：登录成功后自动跳转到首页 `/`

#### 5.2 后端 API 登录（备用）

**登录获取 Token：**
```bash
POST http://localhost:8080/api/auth/login
Content-Type: application/json

{
  "username": "admin",
  "password": "admin123"
}
```

**响应：**
```json
{
  "code": 200,
  "msg": "success",
  "data": {
    "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
    "refreshToken": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
    "expireIn": 7200000,
    "userId": 1,
    "tenantIds": [1, 2],
    "currentTenantId": 1,
    "role": "admin",
    "displayName": "admin"
  }
}
```

#### 5.3 使用 Token 访问 API

**手动调用 API 时，需要在请求头中添加：**
```bash
GET http://localhost:8080/api/document/list
Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...
X-Tenant-Id: 1
```

**说明：**
- `Authorization`：JWT Token，前端从 `localStorage` 自动读取并添加
- `X-Tenant-Id`：当前租户 ID，后端会验证是否在 Token 的 `tenantIds` 列表中
- ⚠️ **租户头缺失一律 fail-closed，不会回落成默认租户**：
  - 业务接口（`/api/document/**`、`/api/rag/**`、`/api/eval/**` 等）拿不到租户上下文时返回 **400**（`租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置`）
  - MCP 通道（`/mcp/**`）缺头返回 **400**，头里的租户不属于该用户返回 **403**
  - 平台级接口（`/api/tenant/list`、`/api/user/list`、`/api/admin/audit-logs` 等）不需要该头
  - 传入的租户**不在** Token 的 `tenantIds` 内时，请求按**未认证**处理（避免越权），需要重新登录或切换租户

#### 5.4 租户切换

1. **进入租户管理**：点击首页顶部"🏢 租户"按钮
2. **选择租户**：在租户列表中点击"选择"按钮
3. **自动更新**：前端自动更新 `localStorage` 中的 `currentTenantId`，后续 API 调用使用新租户 ID

**权限控制：**
- 用户只能选择其 `tenantIds` 列表中的租户
- 非 `admin` 角色用户不可见"创建租户"和"删除租户"按钮

#### 5.5 Token 刷新和过期处理

**自动刷新（前端）：**
- Token 有效期 2 小时（7200 秒）
- 前端检测到 401 错误时，自动跳转到登录页

**手动刷新（API）：**
```bash
POST http://localhost:8080/api/auth/refresh
Content-Type: application/json

{
  "refreshToken": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9..."
}
```

#### 5.6 登出

**前端登出：**
- 点击首页顶部"🚪 登出"按钮
- 自动清除 `localStorage` 中的所有认证信息
- 跳转到登录页

**后端 API：**
```bash
POST http://localhost:8080/api/auth/logout
Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...
```

### 6. Docker Compose 完整部署

凭据统一放在项目根目录 `.env`（从 `.env.example` 复制），随后一条命令即可：

```bash
docker compose up -d app prometheus alertmanager grafana
```

详见下文 [Docker 部署指南 → 一键全量部署与灾备恢复](#一键全量部署与灾备恢复当前实际使用的方式)。

## Docker 部署指南

> 📌 **需要部署到 Kubernetes？** 参见 [Kubernetes 部署指南](docs/k8s-deployment.md)

### 一键全量部署与灾备恢复（当前实际使用的方式）

```bash
# 构建镜像 + 建网络 + 起容器，一条命令完成；镜像已存在时自动跳过构建
docker compose up -d app prometheus alertmanager grafana
```

即使**容器、镜像、网络被全部删除**，上面这一条命令也能全量恢复，无任何手工前置步骤：

- **镜像**：`docker-compose.yml` 的 `app.build: .` 会在镜像缺失时自动触发多阶段构建（首次约 10 分钟，依赖层有缓存）。需强制重建时先执行 `docker compose build app`。
- **网络**：本项目网络 `companyrag-net` 由 Compose 自己创建并托管生命周期，无需手工 `docker network create`。
- **数据库与缓存**：复用外部 `docker_default` 网络中已有的 `pgvector` / `redis` 容器（见 `docker-compose.yml` 的 `dify_default`）。数据落在 pgvector 容器卷与 named volume 中，删容器/镜像/网络都不会丢数据。
- **端口**：`18080`→业务 8081、`19081`→metrics 9081、`9090` Prometheus、`9093` Alertmanager、`3000` Grafana。

启动后验证：

```bash
docker ps --format 'table {{.Names}}\t{{.Status}}'   # company-rag-app 应为 (healthy)
curl http://localhost:19081/actuator/health          # {"status":"UP",...}
```

> 内置的 `postgres` / `redis` 服务挂在 profile `stack` 下、默认不启动（避免与本机已有的 pgvector/redis 抢 5432/6379 端口）。
> 需要项目自带的独立数据库栈时才显式启用：`docker compose --profile stack up -d`。

### 前置条件

- Docker 20.10+
- Docker Compose 2.0+
- 至少 4GB 可用内存
- 模型 API Key（DashScope、SiliconFlow）

### 部署步骤

#### 1. 克隆项目

```bash
git clone https://github.com/your-org/CompanyRag.git
cd CompanyRag
```

#### 2. 配置环境变量

凭据的**唯一契约源**是项目根目录的 `.env`（compose 里写作 `env_file: .env`）：

```bash
copy .env.example .env   # Windows
cp .env.example .env     # Linux/Mac
```

容器专用的拓扑 / 路径差异项放在 `.env.docker`（compose 里 `.env` 之后加载，同 key 优先）：

```bash
copy .env.docker.example .env.docker   # Windows
cp .env.docker.example .env.docker     # Linux/Mac
```

需要在 `.env` 里填的只有凭据与开关类：

```bash
# 【必须配置】API Keys
DASHSCOPE_API_KEY=sk-your-dashscope-api-key
SILICONFLOW_API_KEY=sk-your-siliconflow-api-key

# 【必须配置】数据库 / Redis 密码
POSTGRES_PASSWORD=your_strong_password_here
REDIS_PASSWORD=your_strong_password_here

# 【必须配置】JWT 密钥（Base64 编码）
# 生成方法：openssl rand -base64 32 | tr -d '\n'
# 使用示例密钥应用会拒绝启动
JWT_SECRET=生成的 Base64 字符串

# 【必须配置】Grafana 管理员密码（compose 用 ${VAR:?} 强制校验，缺失直接报错）
GRAFANA_ADMIN_PASSWORD=your_grafana_password

# 【必须配置】业务端口，容器内监听端口，需与 compose 端口映射的容器侧一致
SERVER_PORT=8081
```

> **容器拓扑与路径不要写进 `.env`，写 `.env.docker`。**
> `.env` 面向 IDE 内直接跑 Java（含 Windows 宿主路径）；`.env.docker` 只放容器内差异项：
> `PYTHON_EXEC_PATH=/usr/bin/python`、`SKILLS_PATH`、`AGENT_WORK_DIR`、`UPLOAD_TEMP_DIR`、
> `TZ=Asia/Shanghai`、`MCP_CUSTOM_URL` 等。原样把 Windows 路径注入 Linux 容器会在
> `/app` 下建出字面量目录（实测 `/app/D:`）并让技能脚本找不到解释器。
>
> 唯一例外是 `POSTGRES_HOST` / `POSTGRES_PORT` / `REDIS_HOST` / `REDIS_PORT`：
> 这四项属**网络拓扑契约**，`docker-compose.yml` 的 app 服务用服务级 `environment` 写死
> （`pgvector` / `5432` / `redis` / `6379`），优先级高于任何 env 文件，改 `.env.docker` 也不会生效。
> 这么设计是因为它们必须与 `ports` 映射和 `dify_default` 网络别名保持一致，放开覆盖只会制造不一致。
>
> `.env.docker` 缺失时 compose 仍可启动（该条目声明了 `required: false`），此时容器退回 `.env` 原值，
> 会出现上面说的字面量目录问题，故首次部署务必创建。

#### 3. 准备 PostgreSQL 与 Redis

默认复用本机已有的 PGVector / Redis 容器（挂在 `docker_default` 网络上，别名 `pgvector` / `redis`），
**无需为本项目单独起数据库**。确认它们在跑即可：

```bash
docker ps --format 'table {{.Names}}\t{{.Status}}' | grep -E 'pgvector|redis'
```

若需要项目自带的独立数据库栈（内置服务挂在 profile `stack` 下，默认不启动，避免抢 5432/6379）：

```bash
docker compose --profile stack up -d postgres redis
```

#### 4. 构建应用镜像

> `docker compose up -d` 在镜像缺失时会自动构建，本步骤单独执行只是为了看清构建日志或强制重建。

**方式一：容器内多阶段构建（默认，无需本地 Maven）**

```bash
# 阶段1 maven:3.9-eclipse-temurin-17 编译打包，阶段2 eclipse-temurin:17-jre 运行
# 首次约 10 分钟（依赖层有缓存，之后重构建很快）
docker compose build app
```

**方式二：本地 Maven 构建 + 只替换 jar（最快，适合反复调试）**

```bash
# 本地打包
mvn clean package -DskipTests -pl company-rag-bootstrap -am

# 复用现有镜像的运行层，只替换 /app/app.jar（BASE 指向当前在用的镜像）
docker build --build-arg BASE=company-rag:latest \
  -f Dockerfile.local -t company-rag:latest company-rag-bootstrap/target
```

> 方式一必须走 `-Dmaven.test.skip=true`（Dockerfile 已内置）：`.dockerignore` 排除了 `*Test.java`，
> 只写 `-DskipTests` 会因测试类引用不到而编译失败。

#### 5. 启动

```bash
docker compose up -d app prometheus alertmanager grafana
```

#### 6. 验证部署

```bash
# 查看容器状态（company-rag-app 应为 healthy）
docker ps --format 'table {{.Names}}\t{{.Status}}'

# 查看应用日志
docker logs -f company-rag-app

# 预期看到以下日志表示启动成功：
# TomcatWebServer - Tomcat started on port 8081 (http) with context path '/'
# TomcatWebServer - Tomcat started on port 9081 (http) with context path '/'
# CompanyRagApplication - Started CompanyRagApplication in XX.XXX seconds

# 健康检查（management 端口独立于业务端口）
curl http://localhost:19081/actuator/health
```

#### 7. 访问系统

| 服务 | 地址 | 说明 |
|------|------|------|
| 应用 | http://localhost:18080 | 知识库首页（18080 → 容器内 8081） |
| 健康检查 / 指标 | http://localhost:19081 | management 端口（→ 容器内 9081） |
| PostgreSQL | localhost:5433 | 数据库宿主映射；**容器间互访必须用 5432** |
| Redis | localhost:6379 | 缓存（外部访问） |
| Prometheus | http://localhost:9090 | 监控指标 |
| Alertmanager | http://localhost:9093 | 告警 |
| Grafana | http://localhost:3000 | 可视化（admin / `$GRAFANA_ADMIN_PASSWORD`） |

**首次登录：**
- 用户名：`admin`
- 密码：`admin123`
- ⚠️ 首次登录后请立即修改密码

### 容器网络配置

**容器间通信拓扑（双网络）：**

```
        companyrag-net（compose 创建并托管）          docker_default（dify 项目，external 接入）
   ┌──────────────────────────────────────┐      ┌──────────────────────────────────┐
   │  app ◄── prometheus / alertmanager   │      │                                  │
   │   │        （按服务名互访）            │      │                                  │
   │   └──────────────────────────────────┼──────┼─► pgvector:5432 / redis:6379     │
   │        grafana :3000                 │      │   （docker-pgvector-1 / -redis-1）│
   └──────────────────────────────────────┘      └──────────────────────────────────┘
```

**关键配置说明：**

1. **两个网络各司其职**：
   - `companyrag-net`：compose 顶层 `networks.default` 显式指定名字并自建托管，
     Prometheus / Alertmanager / Grafana 靠服务名解析到 app。
   - `docker_default`：以 `external` 方式接入 dify 项目网络，直接复用其中 `pgvector` / `redis` 别名。

2. **为什么显式指定 `companyrag-net`**：compose 会按项目名推导出默认网络名 `companyrag_default`。
   该名一旦被手工 `network create` 过（不带 compose 标签），compose 会拒绝接管并报
   `has incorrect label com.docker.compose.network`。换一个不冲突的名字后，`up` 不再需要先手工建网。

3. **容器名**：应用 `company-rag-app`，监控 `company-rag-prometheus` / `-alertmanager` / `-grafana`。

4. **环境变量传递**：凭据走根目录 `.env`；拓扑（`POSTGRES_HOST=pgvector`、`REDIS_HOST=redis` 等）
   由 compose 服务级 `environment` 写死覆盖，见上文第 2 步说明。

### 常见问题排查

#### 1. 容器启动失败

**问题：** `Error creating bean with name 'redisson'`

**原因：** 应用连不上 Redis——通常是 `docker-redis-1` 没在跑，或它不在 `docker_default` 网络上

**解决：**
```bash
# 确认 Redis 容器在跑
docker ps --format 'table {{.Names}}\t{{.Status}}' | grep redis

# 确认它挂在 docker_default 且别名为 redis
docker inspect docker-redis-1 --format '{{json .NetworkSettings.Networks}}'

# 在应用容器内验证 DNS 与连通性
docker exec company-rag-app getent hosts redis pgvector
```

> `REDIS_HOST` 由 compose 服务级 `environment` 固定为 `redis`，**改 `.env` 不会生效**，
> 要改拓扑得改 `docker-compose.yml` 的 app 服务。

#### 2. JWT_SECRET 格式错误

**问题：** `Illegal base64 character 2d`

**原因：** JWT_SECRET 不是有效的 Base64 编码

**解决：**
```bash
# 重新生成 Base64 编码的密钥
openssl rand -base64 32 | tr -d '\n'

# 更新 .env 文件
JWT_SECRET=生成的 Base64 字符串
```

#### 3. 数据库连接失败

**问题：** `Failed to resolve 'pgvector'`

**原因：** 应用容器没挂到 `docker_default`，或 pgvector 容器/别名不在了

**解决：**
```bash
# 确认应用挂了两个网络（应有 companyrag-net 与 docker_default）
docker inspect company-rag-app --format '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}'

# 确认 pgvector 在 docker_default 上且别名为 pgvector
docker inspect docker-pgvector-1 --format '{{json .NetworkSettings.Networks}}'

# 容器间必须用容器内端口 5432，宿主机看到的 5433 只是 dify 的端口映射
docker exec company-rag-app getent hosts pgvector
```

#### 4. 内存不足

**问题：** 容器启动后自动退出，日志显示 OOM

**解决：**
```bash
# 增加 Docker 内存限制（Windows/Mac）
# Docker Desktop → Settings → Resources → Memory → 调整为 4GB+

# 或者限制 JVM 堆内存：在 docker-compose.yml 的 app.environment 里加
#   JAVA_TOOL_OPTIONS: "-Xmx2g"
# 然后 docker compose up -d app
```

#### 5. Python 依赖安装失败

**问题：** Docker 构建时 numpy 等包编译失败

**原因：** 缺少编译工具或 PEP 668 限制

**解决：** Dockerfile 已包含以下配置：
- 安装 `build-essential` 编译工具
- 使用 `--break-system-packages` 绕过 PEP 668
- 使用清华镜像源加速下载

#### 6. 文档审批通过后一直停在「处理中 / 生效中」

**现象：** 文档审批已通过，但文档状态长时间停在「处理中」、发布状态长时间停在 `PUBLISHING`（生效中）。
`document_pipeline_state` 中该文档为 `status=FAILED, error_step=VECTORIZE`，日志报：

```
NonTransientAiException: 400 - {"code":20015,"message":"The parameter is invalid. Please check again.","data":null}
```

**根因：** 硅基流动免费 Embedding 模型（`BAAI/bge-large-zh-v1.5`）服务端**间歇性**对合法输入返回
`400/20015`，实测约 4~5% 概率。**与并发无关，也与 chunk 长度无关**——单线程 1 QPS 下失败率与 20 QPS 相同，
失败 chunk 单独重试即成功。致命点在于 Spring AI 把所有 4xx 包成 `NonTransientAiException`（判定不可重试），
整步直接失败 → `markPublished` 不执行 → 发布态永久停在 `PUBLISHING`。

单文档必然卡死：单 chunk 成功率约 96%，整篇全过概率约 `0.96^N`（509 个 chunk 时约 10⁻⁹），
因此整步重试（`vectorize-max-attempts`）无效，重试必须下沉到 **chunk 粒度**。

**已有防护（无需人工干预）：**
- `VectorizeStep` 对单个 chunk 最多重试 4 次、线性退避，仅按错误特征（`20015` / `parameter is invalid`）判定可重试，
  鉴权、维度等真实错误立即抛出
- `DocumentPublishingSelfHealer` 周期性扫描 `FAILED + error_step=VECTORIZE + publish_status=PUBLISHING`
  的文档并自动重投后置段，受冷却期与 `retry_count` 上限（默认 3 次）保护，超限后留人工
- 日志出现 `Embedding 瞬时失败，准备重试` 属**正常自愈痕迹**，不是故障；实测 96% 以上在第 1 次重试即恢复

**手工补跑（自愈额度耗尽时）：**

```bash
# 先登录取 token，再按文档所属租户补跑（会清零 retry_count）
curl -X POST "http://localhost:8081/api/document/{taskId}/retry-step" \
  -H "Authorization: Bearer <token>" \
  -H "X-Tenant-Id: <tenantId>"
```

**注意：** 若后续更换为付费 Embedding 服务或出现真实限流（HTTP 429、`rate limit`、超时），
需扩展 `VectorizeStep.isTransientEmbeddingError` 的可重试判定，否则会退化为同样的卡死现象。

### 清理和重置

```bash
# 停止并删除本项目的容器与 compose 托管网络（数据卷保留）
docker compose down

# 连数据卷一起删除（谨慎：uploads / promdata / grafanadata 会一并清空）
docker compose down -v

# 删除镜像
docker rmi company-rag:latest
```

> `docker compose down` **不会**碰 dify 项目的 `docker-pgvector-1` / `docker-redis-1` 及其数据卷，
> 也不会删 `docker_default` 网络（它是 external 接入的）。业务数据在 pgvector 容器卷里，不受影响。

### 生产环境建议

1. **使用 Docker Compose 管理所有容器**（推荐）
2. **环境变量加密存储**（使用 Docker Secrets 或 Vault）
3. **定期备份数据库**
4. **配置日志收集**（ELK Stack 或 Loki）
5. **启用 HTTPS**（使用 Nginx 反向代理 + Let's Encrypt）
6. **配置健康检查和自动重启**
7. **使用固定版本镜像标签**（避免 `latest` 标签的不确定性）

### 性能调优

**JVM 参数优化：**
```yaml
# docker-compose.yml → app.environment
JAVA_TOOL_OPTIONS: "-Xms2g -Xmx4g -XX:+UseG1GC"
```

**数据库连接池优化：**
```yaml
# application-prod.yml
spring:
  datasource:
    hikari:
      maximum-pool-size: 20
      minimum-idle: 5
      connection-timeout: 30000
```

**Redis 连接池优化：**
```yaml
spring:
  redis:
    lettuce:
      pool:
        max-active: 20
        max-idle: 10
        min-idle: 5
```

## API文档

### 统一对话（Agent 模式，推荐）
```bash
POST /api/chat
Content-Type: application/json
X-Tenant-Id: 1

{
  "query": "怎么申请测试环境？",
  "sessionId": "your-session-id",
  "tenantId": 1,
  "userId": 1
}
```

系统会通过 Agent 编排，LLM 自动判断是否需要调用工具，并生成最终回答。

### RAG独立检索（旧接口，已废弃）
```bash
POST /api/rag/search
Content-Type: application/json
X-Tenant-Id: 1

{
  "query": "什么是微服务架构？",
  "tenantId": 1,
  "topK": 10,
  "rerankTopK": 5,
  "enableRerank": true
}
```

### 流式回答
```bash
POST /api/rag/stream
Content-Type: application/json
X-Tenant-Id: 1

{
  "query": "什么是微服务架构？",
  "tenantId": 1
}
```

### 文档上传
```bash
POST /api/document/upload
Content-Type: multipart/form-data
X-Tenant-Id: 1

file: @document.pdf
```

> **发布审批链路（接入通用工作流底座，`publish.approval.enabled` 控制，默认免审）**
>
> 上传后管道前置段（解析→切分→入库）与发布态解耦：`rag_document.status` 描述 ETL 进度（-1/0/1/2），`rag_document.publish_status` 描述"是否对检索可见"（六态，唯一权威源，见 sql/init.sql）。
>
> - **免审模式**（默认 `enabled=false`）：管道跑完直接异步向量化并 `markPublished` 上架，全自动。
> - **审批模式**（`enabled=true`）：前置段后置 `PENDING_APPROVAL`，发 `DocumentChunkReadyEvent` 由 `DocPublishApprovalTrigger` 自动送审 → 工作流 `doc-publish-approval` 图在人工门 `approvalGate` 挂起（落 checkpoint + PENDING 审批单）→ 审批人在审批中心「发布审批」Tab 决策：通过 → `DocPublishApplyResultNode` 置 `PUBLISHING` 并投递后置异步向量化；拒绝 → `REJECTED`；超时 → `WorkflowReconcileJob` 三表联动置 `EXPIRED`。
> - 运行期切换 `publish.approval.enabled` 只影响新上传，在途任务按提交时的路径跑完。
> - 手动补送/查询入口：`POST /api/document/{id}/publish-approval`。
>
> 详见上节「🧩 通用工作流底座」。

### 会话管理
```bash
# 创建会话
POST /api/session
Content-Type: application/json
X-Tenant-Id: 1
{"title": "新会话"}

# 获取会话列表
GET /api/session/list?page=1&size=20
X-Tenant-Id: 1

# 获取会话详情（聊天记录）
GET /api/session/{sessionId}
X-Tenant-Id: 1

# 删除会话
DELETE /api/session/{sessionId}
X-Tenant-Id: 1

# 更新会话信息
PUT /api/session/{sessionId}
Content-Type: application/json
X-Tenant-Id: 1
{"title": "新标题", "tags": ["tag1"]}
```

### 用户管理（仅管理员）
```bash
# 创建用户
POST /api/user
Content-Type: application/json
X-Tenant-Id: 1
{
  "username": "newuser",
  "password": "initial123",
  "displayName": "新用户",
  "email": "user@example.com",
  "role": "user",
  "tenantIds": [1, 2]
}

# 查询用户列表（支持筛选）
GET /api/user/list?role=user&tenantId=1&status=1&username=test
X-Tenant-Id: 1

# 查询用户详情
GET /api/user/{userId}
X-Tenant-Id: 1

# 更新用户
PUT /api/user/{userId}
Content-Type: application/json
X-Tenant-Id: 1
{
  "displayName": "更新后的名称",
  "email": "new@example.com",
  "role": "admin",
  "tenantIds": [1],
  "password": "" // 留空表示不修改密码
}

# 删除用户（级联删除关联表数据）
DELETE /api/user/{userId}
X-Tenant-Id: 1
```

**权限控制：**
- 所有用户管理 API 需要 `admin` 角色权限（后端 `@PreAuthorize("hasRole('ADMIN')")`）
- 前端仅管理员可见"👤 用户"导航按钮

### 审计日志（仅管理员）
```bash
# 分页查询审计日志（支持筛选）
GET /api/admin/audit-logs?page=1&size=20&action=LOGIN&tenantId=1&userId=1&startTime=2026-09-01 00:00:00&endTime=2026-09-06 23:59:59
Authorization: Bearer <token>   # 需 admin 权限
```

**请求参数：**
- `page` / `size`：分页（默认 1 / 20）
- `action`：动作类型（`LOGIN`/`LOGOUT`/`LOGIN_FAILED`/`UPLOAD_DOCUMENT`/`EXECUTE_TOOL`/`DATABASE_QUERY`/`DOWNLOAD`/`CODE_SEARCH`/`KNOWLEDGE_BASE_SEARCH`/`MCP_TOOL`）
- `tenantId`：租户 ID（可选）
- `userId`：用户 ID（可选）
- `startTime` / `endTime`：时间区间（可选，格式 `yyyy-MM-dd HH:mm:ss`）

**响应（`R<PageResult>`）：**
```json
{
  "code": 200,
  "msg": "success",
  "data": {
    "records": [
      {
        "id": 1,
        "tenantId": "1",
        "userId": 1,
        "actionType": "LOGIN",
        "targetType": "AUTH",
        "targetId": null,
        "detail": "用户登录成功",
        "ipAddress": "127.0.0.1",
        "createdAt": "2026-09-06 09:30:00"
      }
    ],
    "total": 1024,
    "page": 1,
    "size": 20
  }
}
```

> **审计页面**：浏览器访问 `http://localhost:8080/audit-log.html`（需 admin 权限）即可在可视化界面查询。

## Agent 工具详解

系统内置 4 个 Agent 工具，由 LLM 在对话过程中根据用户问题自主决定是否调用。以下详细介绍每个工具的使用场景和触发示例。

### 1. 🔍 知识库搜索工具（searchKnowledgeBase）

> **核心 RAG 工具，企业知识问答的入口**

- **位置**：`company-rag-rag/.../tools/KnowledgeBaseTool.java`
- **@Tool 名称**：`searchKnowledgeBase`
- **依赖服务**：`RagSearchService`（混合检索 + Cross-Encoder Rerank）
- **数据来源**：已上传至 PostgreSQL PGVector 的文档向量库

#### 使用场景

| 场景 | 示例问题 |
|------|---------|
| 查询 README / 项目说明 | "这个项目的架构是什么样的？" |
| 查询设计文档 | "用户模块的数据库表结构是怎样的？" |
| 查询操作手册 / FAQ | "如何部署这个系统？" |
| 查询流程规范 | "代码提交流程是什么？" |
| 查询技术文档 | "PGVector 的索引类型是什么？" |

#### 触发示例

用户提问后，LLM 判断问题涉及**知识库文档内容**时自动调用：

```
用户：怎么申请测试环境？
→ LLM 调用 searchKnowledgeBase(question="怎么申请测试环境？")
→ RAG 引擎执行混合检索（向量 + 全文检索）+ Rerank 重排序
→ 返回带引用来源的答案给 LLM
→ LLM 生成自然语言回复
```

```
用户：这个系统的技术栈有哪些？
→ LLM 调用 searchKnowledgeBase(question="系统技术栈", topK=5)
→ 返回 README 中技术栈相关片段
```

#### 返回格式

```json
{
  "success": true,
  "answer": "找到以下相关文档片段：\n\n[1] 来源：README.md\n...",
  "citations": [
    {
      "documentName": "README.md",
      "snippet": "系统基于 Spring Boot 3.4...",
      "score": 0.92,
      "chunkIndex": 3
    }
  ]
}
```

#### 触发条件

LLM 判断用户问题涉及**企业内部知识**（文档、手册、规范、说明等）时触发。**不会**搜索源代码文件（.java/.ts/.py 等）。

---

### 2. 🗄️ 数据库查询工具（database_query）

> **业务数据查询入口，通过自然语言查询数据库**

- **位置**：`company-rag-agent/.../tool/DatabaseQueryTool.java`
- **@Tool 名称**：`database_query`
- **安全措施**：仅允许 SELECT、禁止 DDL/DML、自动 LIMIT 100 行、危险关键字检测

#### 使用场景

| 场景 | 示例问题 |
|------|---------|
| 查询用户信息 | "查看用户表结构" 或 "查询所有用户" |
| 查询订单数据 | "最近10个订单有哪些？" |
| 查询产品信息 | "产品表有哪些字段？" |
| 数据统计 | "总共有多少用户？" |

#### 触发示例

```
用户：查看用户表有哪些字段？
→ LLM 调用 database_query(sql="SELECT column_name, data_type, is_nullable FROM information_schema.columns WHERE table_name = 'sys_user'")
→ 返回用户表的列名、数据类型、是否可空信息
```

```
用户：查询所有启用的租户
→ LLM 调用 database_query(sql="SELECT * FROM sys_tenant WHERE status = 1")
→ 返回租户列表数据
```

#### 安全机制

1. 仅允许 `SELECT` 语句
2. 禁止关键字：`DROP`、`DELETE`、`UPDATE`、`INSERT`、`TRUNCATE`、`ALTER`、`CREATE` 等
3. 自动添加 `LIMIT 100`（如果未指定）
4. 表名校验：仅允许字母、数字、下划线

---

### 3. 📄 API 文档工具（api_doc）

> **动态扫描系统所有 REST 端点，生成 API 文档**

- **位置**：`company-rag-agent/.../tool/ApiDocTool.java`
- **@Tool 名称**：`api_doc`
- **依赖**：Spring `RequestMappingHandlerMapping`（运行时动态扫描）

#### 使用场景

| 场景 | 示例问题 |
|------|---------|
| 查看所有 API | "系统有哪些接口？" |
| 查看特定 API | "上传文档的接口是什么？" |
| 查看 API 详情 | "搜索接口的请求参数有哪些？" |

#### 触发示例

```
用户：系统有哪些 API 接口？
→ LLM 调用 api_doc(filter=null)
→ 返回所有 Spring MVC 端点列表（HTTP 方法 + 路径 + Controller 方法）
```

```
用户：上传文档的接口是什么？
→ LLM 调用 api_doc(filter="upload")
→ 返回包含 "upload" 关键字的所有端点
```

#### 返回格式

```
## API 文档
n### 认证说明

**所有 API 请求需要在 Header 中携带 JWT Token：**
```
Authorization: Bearer <your-token>
```

Token 通过登录接口 `/api/auth/login` 获取，有效期 2 小时。过期后使用刷新令牌 `/api/auth/refresh` 刷新。

> **Refresh Token 为真轮换（一次性）**：登录时签发 `jti`，并写 Redis 白名单 `auth:refresh:jti:<jti> → userId`（TTL 与 refresh 有效期一致，7 天）。刷新时原子执行「校验旧 jti 归属 → 删旧 → 写新」，旧 token 再用返回 401——因此泄露的 refreshToken 无法在 7 天内无限续期。登出会吊销当前 `jti`（从 access token 取，与 refresh 共用）。
> 前端 `static/auth-client.js` 统一处理 401：静默刷新 → 用新 token 重试一次；并发 401 单飞；多 tab 同时过期时，若另一 tab 已抢先轮换，失败方重读 `localStorage` 视为成功，不踢用户下线。
> 修复前签发的**无 jti 旧 refreshToken 一律失效**，需重新登录一次。

  [POST] [/api/document/upload] -> DocumentController.upload()
  [POST] [/api/rag/search] -> ChatController.ragSearch()
  [POST] [/api/chat] -> ChatController.chat()
  ...
```

---

### 4. 💻 代码搜索工具（code_search）

> **在项目源码目录中搜索代码片段**

- **位置**：`company-rag-agent/.../tool/CodeSearchTool.java`
- **@Tool 名称**：`code_search`
- **搜索范围**：`${app.code-search.src-base}`（默认项目根目录 `user.dir`）
- **配置说明**：
  - 默认值：项目根目录（应用启动时的工作目录）
  - 自定义路径：通过环境变量 `CODE_SEARCH_SRC_BASE` 或配置文件 `app.code-search.src-base` 指定
  - 适用场景：Docker 部署、特殊项目结构、多代码仓库联合搜索

#### 使用场景

| 场景 | 示例问题 |
|------|---------|
| 搜索关键词 | "搜索代码中哪里用到了 RedisTemplate" |
| 按文件类型搜索 | "搜索所有 Controller 中关于 session 的代码" |
| 代码定位 | "RagSessionServiceImpl 在哪个包？" |

#### 触发示例

```
用户：搜索代码中哪里用到了 RedisTemplate
→ LLM 调用 code_search(keyword="RedisTemplate", fileExtension=null)
→ 返回所有包含 "RedisTemplate" 的文件路径和匹配行
```

```
用户：Controller 中关于 session 的代码有哪些？
→ LLM 调用 code_search(keyword="session", fileExtension=".java")
→ 返回所有 .java 文件中包含 "session" 的代码行
```

#### 返回格式

```
./src/main/java/.../RagSessionServiceImpl.java: public class RagSessionServiceImpl implements RagSessionService {
./src/main/java/.../SessionController.java: public class SessionController {
./src/main/java/.../ChatController.java: private final RagSessionService ragSessionService;
...
```

---

### 工具选择决策流程

```
用户提问
    │
    ▼
┌─────────────────────────────┐
│    LLM 分析问题意图          │
└─────────────────────────────┘
    │
    ├── 涉及企业知识/文档内容 ──→ searchKnowledgeBase（RAG 检索）
    │
    ├── 涉及业务数据库数据  ──→ database_query（SQL 查询）
    │
    ├── 涉及系统 API 接口   ──→ api_doc（扫描端点）
    │
    ├── 涉及项目源码        ──→ code_search（代码搜索）
    │
    └── 以上都不涉及        ──→ LLM 直接回答（无需工具）
```

### 工具配置

工具注册配置位于 `company-rag-rag/.../config/AgentToolConfig.java`，通过 Spring AI 的 `ToolCallbackProvider` 自动注册所有带 `@Tool` 注解的方法。

```java
@Bean
public ToolCallbackProvider toolCallbackProvider(
        List<Object> toolBeans,
        ToolCallingManager toolCallingManager) {
    return ToolCallbackProvider.from(toolBeans, toolCallingManager);
}
```

所有工具 Bean 通过 Spring 容器自动注入，无需手动注册。新增工具只需：
1. 创建 `@Component` 类
2. 在方法上添加 `@Tool(name = "...", description = "...")` 注解
3. Spring AI 自动发现并注册

### 🛡️ Agent 运行期稳健性（Robustness）

> 围绕工具输出链路与敏感信息出口的一次加固，详见 `docs/superpowers/specs/2026-10-24-agent-runtime-robustness-design.md`。

**1. 子进程输出边跑边读（消灭假超时）**

`ExecuteTool` 原实现在超时前先 `waitFor(60s)`，进程退出后才读 stdout/stderr。脚本输出一旦超过管道缓冲就会阻塞写端，表现为「莫名超时 + 零诊断信息」，Agent 无法自我修正，运维无法定位。

重构后由守护线程 `OutputCapture` 边跑边读，进程侧永不阻塞：
- 保留输出**前 32KB**（超过部分丢弃，避免全文进入 LLM 上下文）；
- 超时返回「超时提示 + 已捕获的输出片段」，仍保留诊断信息；
- 实测同一大输出场景：改造前约 60s 假超时 → 改造后约 `0.94s` 返回截断头部；真超时分支约 `60.19s` 返回并携带已捕获输出。

**2. 敏感信息统一脱敏**

- 敏感字段词表收敛为共享常量 `SensitiveFields.NAMES`（15 词，由原 `DatabaseQueryTool` / `SqlSchemaValidator` 两套取并集下沉），`DatabaseQueryTool`、`SqlSchemaValidator`、`SensitiveDataRedactor` 三方共同引用，杜绝漂移。
- 新增纯静态脱敏器 `SensitiveDataRedactor`（无配置开关，脱敏必须无条件生效），支持键名规则 + 值特征规则（`sk-`、`Bearer xxx`、`password=` 等），fail-closed（脱敏失败整字段置 `[REDACTED]`）。脱敏顺序固定「先脱敏、后截断」，避免敏感串跨截断边界漏脱敏。
- **落库出口**：审批单 `args_json` 落库前缀 `redact()`，只遮 value、保留 key 名与结构——审批人仍能判断「这次调用带了 password 参数」，详见 `ToolApprovalService.toJson()`。
- **日志出口**：`ToolCallRecorder.recordStart()` 先脱敏再截断，避免含令牌的入参摘要写入 INFO 日志。
- **查询结果**：`database_query` 命中敏感列的值遮成 `***`。
- 实测结论：审批中心列表省略号 + `title` 悬浮全文、详情弹窗全文，命令意图（`curl`、域名）、非敏感字段正常保留，`ToolApprovalServiceTest` 已锁定判断依据。

**3. 审批门启用护栏**

`agent.approval` 同步轮询实现会阻塞调用线程，Agent 线程池有效并发=4，4 个并发待审批即阻塞后续请求。`application.yml` 审批段已加「启用前必读」警示，正式开启 `AGENT_APPROVAL_ENABLED=true` 前需先完成审批门异步化改造（见 spec §6）。

**4. 本地提交门禁（替代外部 CI）**

无外部 CI 时由本地门禁兜底质量：
- `scripts/verify.sh`：窄范围编译 + 受影响模块测试 + 模块依赖校验，`--full` 全量；`pre-push` hook 在执行推送时自动触发。
- `scripts/check-module-deps.sh`：机器校验 R1（模块依赖无环 + 分层白名单）。
- 启用方式：`git config core.hooksPath .githooks`。
- 配套 `.gitattributes` 锁定 shell 脚本为 LF（Windows `core.autocrlf` 防 `bad interpreter`）。



### Token成本优化
1. **语义切分**减少冗余块，提升Token利用率
2. **两级缓存**避免重复计算
3. **动态Top-K**根据query复杂度调整检索数量
4. **Prompt压缩**去除低价值上下文

### 召回率提升
1. **多路混合检索**：向量 + 全文 + 模糊三路召回，动态权重融合
2. **Cross-Encoder Rerank**：精排 Top-K 准确率提升 15-30%
3. **滑动窗口重叠**：减少信息断裂
4. **句边界感知**：切分时保持语义完整性

## 项目结构

```
company-rag/
├── company-rag-common/        # 公共模块(常量/异常/工具)
├── company-rag-tenant/        # 多租户模块(上下文/拦截器/权限)
├── company-rag-document/      # 文档模块(解析/切分策略)
│   └── splitter/
│       ├── FixedSizeSplitter      # 固定大小切分
│       ├── SlidingWindowSplitter  # 滑动窗口切分
│       └── SemanticChunkSplitter  # 语义边界切分(RSE风格)
├── company-rag-rag/           # RAG核心(检索/Rerank/缓存/Prompt)
│   ├── service/               # RAG检索服务 + 熔断限流配置
│   ├── rerank/                # Cross-Encoder重排序
│   ├── cache/                 # 两级缓存管理
│   ├── prompt/                # Prompt模板管理
│   └── observability/         # Prometheus指标埋点
├── company-rag-agent/         # Agent模块(MCP工具)
│   ├── tool/                  # 数据库查询/代码检索/API文档/执行工具
│   ├── approve/               # 工具审批门(审批单/服务/超时收敛器)
│   └── service/               # Agent编排服务
├── company-rag-workflow/      # 通用工作流底座(CompiledGraph引擎/checkpoint/审批)
├── company-rag-mcp/           # MCP 服务端(工具暴露)
├── company-rag-mcp-client/    # MCP 客户端(外部 MCP server 接入与探活)
├── company-rag-web/           # Web层(Controller + 前端页面)
├── company-rag-bootstrap/     # 启动模块(配置/入口)
├── sql/                       # 数据库初始化脚本
├── docker-compose.yml         # Docker编排
├── Dockerfile                 # 多阶段构建
└── prometheus.yml             # 监控配置
```

## 数据库说明

### 数据库初始化

**重要说明**：本项目**不使用 Flyway**。依赖（`flyway-core` / `flyway-database-postgresql`）与 `spring.flyway.*` 配置均已移除，结构变更只有两条生效路径：

1. **启动兜底**：`SchemaMigrationConfig`（`company-rag-bootstrap`）在每次启动时幂等遍历 `tenant_%` schema 补列/补表/补索引/补 RLS，覆盖存量环境的绝大多数漂移。
2. **DBA 手工通道**：`sql/migrations/V*.sql`，按 `sql/migrations/README.md` 的顺序与前置条件人工执行。

#### 首次部署

1. 用 `sql/init.sql` 建库建表（docker compose 的 postgres 首次启动会自动执行；K8s 用 `k8s/initdb-configmap.yaml`）。
   它只建 **public 层**：扩展、`sys_tenant`/`sys_user`/`sys_user_tenant_rel`/`audit_log`、
   `company_rag_app` 角色、RLS 函数，以及种子数据（租户 `default`、账号 `admin`/`admin123`）。
   租户业务表**不在** `init.sql` 里（第 83~263 行是注释块），由第 3 步应用代码创建。
2. 按 `sql/migrations/README.md` 顺序以 superuser 执行 `V1` ~ `V7`，**必须在应用首次启动之前**。
   - 平台级超级管理员账号：`admin`（密码：`admin123`，**首次登录后立即修改**）——`init.sql` 已建，V3 幂等跳过
   - 默认租户：`init.sql` 建的是 `tenant_code='default'`（schema `tenant_default`）；
     V3 建的是 `tenant_code='tenant_default'`（schema `tenant_tenant_default`），**两者会并存**
   - 因此全新环境**建议整体跳过 V3**；若已执行，需手工 `ALTER SCHEMA tenant_tenant_default OWNER TO company_rag_app`
     并清理重复租户，详见 `sql/migrations/README.md` 的「已知缺口」
3. 启动应用：`tenantSchemaInitializer` 对 `schema_name` 为空的租户执行 `createTenantSchema`
   （建 schema + 业务表 + RLS + GRANT + 全文检索），随后 `SchemaMigrationConfig` 幂等兜底。
4. 应用首启建完租户 schema 后，再以 superuser 执行一次 `V8__transfer_tenant_table_ownership.sql`：
   把租户业务表属主从 `postgres` 转给 `company_rag_app`。**不跑这一步，`SchemaMigrationConfig` 的后续 DDL
   会因 `must be owner` 被降级为 WARN 而永不生效**（新增列/索引/RLS 策略静默丢失）。存量环境同样只需跑一次。
5. `sql/_archive/` 下历史脚本**不要执行**，`sql/seed-it.sql` 仅 IT 回归用。

**验证初始化完成：**
```bash
# 验证 admin 账号创建成功
psql -h localhost -U postgres -d company_rag -c "SELECT username, role FROM sys_user WHERE username='admin';"

# 验证默认租户创建成功（init.sql 建的是 'default'）
psql -h localhost -U postgres -d company_rag -c "SELECT tenant_code, tenant_name, schema_name FROM sys_tenant;"

# 验证租户 schema 与向量表就位
psql -h localhost -U postgres -d company_rag -c "\dt tenant_default.*"
```

> ⚠️ 库里**不存在** `flyway_schema_history` 表（Flyway 从未执行过），不能用它判断初始化是否完成，请用上表的业务对象直接验证。

#### 已部署系统升级

新增结构变更的正确做法：

1. 在 `sql/migrations/` 下新增 `V<版本>__<描述>.sql`，版本号严格递增，脚本必须幂等（`IF EXISTS` / `IF NOT EXISTS`）。
2. 在 `sql/migrations/README.md` 的清单里登记版本、日期、作用 schema 与是否幂等。
3. 由 DBA 以 superuser 手工执行；若属于"存量环境通用兜底"，同时补进 `SchemaMigrationConfig`。

> `company-rag-bootstrap/src/main/resources/db/migration/` 下的 V0~V4 是历史存档，**不会被任何机制执行**，仅作 SQL 参考，已计划删除。

#### 方式二：使用 DBeaver 等 GUI 工具

打开 DBeaver → 连接数据库 → 右键 SQL 文件 → 执行脚本。生产环境请走受控的 DBA 流程，不要手工改结构后不留脚本。

详见：`sql/migrations/README.md`

### 表结构概览

| 表名 | 说明 | 是否公共表 |
|------|------|-----------|
| sys_tenant | 租户信息 | 是 |
| sys_user | 用户信息 | 是(tenant_id隔离) |
| rag_document | 文档元数据 | 是(tenant_id隔离) |
| doc_chunk | 文档切分块 | 是(tenant_id隔离) |
| vector_store | 向量存储(PGVector) | 是(metadata->>'tenant_id'过滤) |
| rag_session_meta | 会话元信息 | 是(tenant_id隔离) |
| rag_session | 对话历史明细 | 是(tenant_id隔离) |
| answer_eval_result | 回答评估结果（relevancy/correctness/faithfulness 三维） | 是(tenant_id隔离, RLS) |

### PGVector 说明

- 向量维度: 1024（OpenAI 兼容 Embedding 模型，默认硅基流动 text-embedding）
- 索引类型: HNSW (余弦距离)
- 距离算法: COSINE_DISTANCE

## License

MIT License
