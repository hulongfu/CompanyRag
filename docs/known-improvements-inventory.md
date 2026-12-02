# CompanyRag 当前已知待完善项盘点清单

> 说明：本文档为审计/盘点产物，作为后续优化工作的依据，不代表已批准实施。
> 盘点日期：2026-09-09。基于当前 main（30857e5）代码、文档与 git 状态逐项核实。
> 更新记录：
> - 2026-09-12 回填真库 IT（A1 已通过本地一键脚本 run-it.sh 落地，仍需 CI 触发方案）；C1-C4 仓库卫生项已处理归档。
> - 2026-09-12 A2/B2/A3 已实施：新增 quality profile（JaCoCo `prepare-agent` 生效；Checkstyle 0 violations）；`MultiRetrieveIntegrationTest`（@Disabled 模板）迁移至 bootstrap 模块为 `MultiRetrieveIntegrationIT` 并激活，`run-it.sh --all` 实际执行该 IT（测试 4/4 通过）。见下方"A2/B2/A3 实施结果"。

---

## 一、总体结论

项目已具备高完成度工程水准：多模块架构清晰、核心 RAG 链路（解析→切分→向量化→混合检索→Rerank→缓存→流式→审计→监控→追踪）完整、交付纪律严格（deploy-log 每提交留证）。**主代码（company-rag-*/src/main）已无遗留 TODO/FIXME 空实现**——历史上标注为"TODO 空实现"的审计落库（`TenantServiceImpl.recordAuditLog`）当前已委托 `AuditLogServiceImpl` 真实落库，已闭环。

但"无 TODO"不等于"无待完善"。以下按四类列出剩余空间。

---

## 二、待完善项明细

### A. 测试盲区（最需优先级）

| # | 项 | 现状证据 | 风险 |
|---|----|---------|------|
| A1 | PG 真库集成测试被跳过 | `MultiRetrieveIntegrationTest`、`AuditLogTenantIsolationIT`、`RlsIsolationTest` 均带 `@EnabledIfSystemProperty(it.pg=true)` 守卫；无 PG 的 CI 中整类 Skipped | RAG 向量检索、租户 RLS、审计隔离这些**核心正确性**在常规 CI 无覆盖 |
| A2 | 无测试覆盖率度量 | 路线图 L2 项"单元测试覆盖 ≥80%""JaCoCo"均未勾选；当前 64 测试但无覆盖率门禁 | 回归风险不可量化 |
| A3 | 无 RAG 全链路集成测试 | 路线图 L2"集成测试覆盖 RAG 全链路"未勾选 | 端到端回归无自动保障 |

### B. 已声明的规划/路线图未落地

| # | 项 | 现状证据 | 来源 |
|---|----|---------|------|
| B1 | L1 阶段多项"本次完成"仍为未勾选态 | L1 下 4 项（设计知识库文档化 / Harness 产出物 / AGENTS.md / SOP）虽已实际产出，但勾选框仍为 `[ ]` | `PRACTICE-ROADMAP.md` L12-16 |
| B2 | 代码质量工具未集成 | L2"Checkstyle / PMD / JaCoCo"未勾选，pom 未见相关插件配置 | `PRACTICE-ROADMAP.md` L21 |
| B3 | CI/CD 管道未搭建 | L2"CI/CD 管道搭建"未勾选 | `PRACTICE-ROADMAP.md` L22 |
| B4 | API 文档自动生成待落地 | L2"SpringDoc OpenAPI 自动生成"未勾选（注意：生产侧已反向下调 `permit-swagger`，需权衡开放策略） | `PRACTICE-ROADMAP.md` L23 |
| B5 | 远期项未排期 | L3 性能压测、安全渗透、高可用、多区域容灾均未勾选 | `PRACTICE-ROADMAP.md` L25-29 |

### C. 仓库卫生与安全残留

| # | 项 | 现状证据 | 建议 |
|---|----|---------|------|
| C1 | 未提交改动未归位 | `git status` 显示 ` M deploy-log.md`（已改未提交） | 及时提交或明确丢弃 |
| C2 | 未跟踪产物未忽略 | `?? agent_skills/file-manager/scripts/__pycache__/` 未被 `.gitignore` 覆盖 | `.gitignore` 补充 Python `__pycache__/`、`*.pyc` |
| C3 | 根目录一次性脚本/报告混乱 | `cleanup-env-*.sh`、`secret-replacements.txt`、`修复完成报告.md`、`最终修复说明.md`、`SESSION_HISTORY_FIX.md`、`GenPass.class`/`GenPass.java` 散落根目录 | 历史敏感信息清理遗留物，宜归档到独立 `docs/_archive/` 或 `tools/` 并规整 |
| C4 | `.gitignore` 覆盖不全面 | 已覆盖 `.env*`、`k8s/secret.generated.yaml`，但缺 Python 产物、部分临时报告后缀 | 补充 `*.pyc`/`__pycache__/` 及临时文件规则 |
| C5 | 敏感信息历史记录风险持续 | 根目录多个 `*-replacements.txt`、`cleanup-env` 脚本，说明发生过 API Key 误提交后清理事件 | 建议用 `git filter-repo` 彻底清除历史敏感提交，而不只依赖后续 ignore（需用户批准后执行） |

### D. 其他观察（非阻塞）

| # | 观察 | 说明 |
|---|------|------|
| D1 | 模块可观测性文档与实现存在序号漂移 | deploy-log 中提交序与文件简述偶有"待推送/已推送"重复记录，易造成追溯歧义 |
| D2 | `sql/init.sql` 与运行时建表逻辑需保持同步 | 历史上出现过"部署漂移"（Flyway 被 exclude），虽已用 `SchemaMigrationConfig` 兜底，但真实同步面是 **4 类 5 处**：`TenantServiceImpl.buildCreateTableSql`（8 张表）/ `buildCreateIndexSql`（14 个索引，含 1 个 UNIQUE）、`SchemaMigrationConfig` 的 9 个 runner、`sql/init.sql`（业务表模板段 + 纯注释存档段）、`sql/migrations/V1–V9`（DBA 手动通道），以及 `WorkflowDdl` / `EvalRegressionReportDdl` 两个单一 DDL 源类。`answer_eval_result` / `document_pipeline_state` 两张表**无** Ddl 源类，由 `DdlSyncGuardTest` 机器守卫列名/索引名/RLS/GRANT 角色一致性；`tool_approval_request` 由既有 `ToolApprovalDdlConsistencyTest`（7 个用例）守卫，本轮不重复覆盖。已知有意差异（守卫均已在测试类 javadoc 显式登记、不做机器全等）：`rag_session.feedback` 可空性差异只比代码两侧、不纳入 `init.sql`；`feedback` 索引列差异只比索引名、不比列；`document_pipeline_state` 的表级 GRANT 只在 runner 侧（tenant 侧走 `createTenantSchema` 的 schema 级批量授权、不可反射），守卫对该表只比 runner 侧。**口径订正**：本项旧称"三处同步"已不成立（该措辞仅描述 `workflow_definition` 单表的三点，见 `docs/superpowers/plans/2026-10-27-agent-selectable-workflow.md:344`），全量同步面以上述"4 类 5 处"为准；`SchemaMigrationConfig` 经 `93d2311` 抽出 `TenantSchemaMigration` 骨架后为 **553 行**（旧登记的 633 行是收敛前快照），其 9 个 runner 由 `SchemaMigrationRunnerCoverageTest`（24 例）/ `TenantSchemaMigrationTest`（21 例）/ `DdlSyncGuardTest`（8 例）/ `ToolApprovalDdlConsistencyTest`（7 例）/ `SchemaMigrationToolApprovalInterruptTest`（4 例）共 64 例覆盖 |
| D3 | 单文件体量无机器阈值 | `conventions.md` 只约束行宽（≤120）与单方法（≤50 行），`iron-rules.md` 无文件行数上限，故"某文件行数失控"不可机器判定、无法复现。现状实测：`ExecuteTool.java` 1015 行（0 行超 120 宽；`resolveSkillScript` 已按候选构造/信任锚校验/技能目录兜底拆为 3 个私有方法，全部 ≤50 行）、`SchemaMigrationConfig.java` 553 行。若需作为审阅硬指标，须先在 `conventions.md` 定义阈值（如 ≤800 行），否则不宜以"体量失控"下结论 |
| D4 | 「生效失败文档放行删除」与自愈收敛器存在**孤儿向量**竞态（2026-12-02 已知遗留） | `DocumentParseServiceImpl.requireTerminatedPipelineForDelete` 读 `document_pipeline_state` 是普通 MVCC 读、**不加行锁**，读到的是「读取那一刻之前已提交」的快照，故「读到 `FAILED`」不等于「无执行体被投递」：`DocumentPublishingSelfHealer.claim`（`:216-222`）只要**在守卫读之后**提交即可（若 claim 先提交，守卫读到 `VECTORIZING` 会走 409，竞态不成立 —— 时序不可颠倒）。守卫放行删除但未提交时，后置段 `VectorizeStep:47/:51` 看不到未提交的 DELETE，会照常 embed 并 `INSERT INTO vector_store` ⇒ 文档/chunk/state 全删而**向量残留**；`FullTextRetriever:39-43` 直接查 `vector_store` 且不 join `rag_document`，孤儿向量**可被检索命中**。窗口宽度 = 后置段整个向量化耗时（`VectorizeStep`/`PipelineStepExecutorTemplate` 均无 `@Transactional`，`selectById` 与 `INSERT` 之间夹 N 次 embed 网络调用），仍要求 claim 恰落在守卫读与删除提交之间，概率低但非零；**未做并发实测**，属时序逻辑推演。**未修复原因**：本轮严格限定在 spec 的最小范围（只放开守卫判据分支），加锁属新增并发控制、需独立设计。收敛方向：守卫放行前对该文档 state 行 `SELECT ... FOR UPDATE`，使自愈 `claim` 阻塞至删除提交、`WHERE status='FAILED'` 命中 0 行而让路；代价是守卫多一次带锁查询。详见 `docs/superpowers/specs/2026-12-02-failed-publishing-document-deletion-design.md` §3.4（已按本条订正）与 §9 |
| D5 | 跨租户删除返回 `200 success` 而非 404（2026-12-02 真机验收中实测发现，**既有缺陷**，非删除守卫放开引入） | `DocumentPublishServiceImpl.currentPublishStatus:81-85` 在文档不存在或 `tenantId` 不匹配时返回 `null`；`DocumentParseServiceImpl.deleteDocument:180-196` 的四个守卫全部用常量 `equals(publishStatus)` 比对，`null` 一个都不命中 ⇒ **静默跳过全部删除保护**直接进入删除流程。实测：以 `X-Tenant-Id: 16` 删租户 1 的文档返回 `{"code":200,"msg":"success"}`，而该文档随后以 `X-Tenant-Id: 1` 仍可查到并正常删除，即本次跨租户调用**零数据副作用** —— 兜住数据的是 schema 隔离 + `FORCE ROW LEVEL SECURITY`，不是守卫逻辑。风险面与常见越权相反：不是泄露他租户数据，而是**给越权调用返回成功语义**，调用方会误判「已删除」；且与同类入口 `getDocumentDetail`（显式 `BizException(404)`）口径不一致，同一资源两套越权语义。**未修复原因**：与本轮「放开生效失败文档删除」无因果关系，混改会让删除守卫这次变更承担无关的越权语义调整，回归面不可控。收敛方向：`deleteDocument` 开头对 `publishStatus == null` 直接 404，与 `getDocumentDetail` 对齐；配套补一条跨租户删除断言 404 的用例（现有 `DocumentDeleteGuardTest` 无此场景）。**已修复（2026-12-02）**：`DocumentParseServiceImpl.deleteDocument` 在读取 `publishStatus` 后、四个既有守卫之前新增 `if (publishStatus == null) throw new BizException(404, "文档不存在：ID=" + id);`（方案 A），`currentPublishStatus` 契约零改动、其余 4 个调用点逐个复核均为 fail-closed 故未动、零 SQL/DDL/配置。`DocumentDeleteGuardTest` 新增 3 例（越权 404 + 文案与 `getDocumentDetail` 逐字一致 + `NONE` 不被新判据误伤，13→16 例），`DocumentParseServiceImplEventTest` 补 1 个 `currentPublishStatus` stub（该类默认 `STRICT_STUBS`）。真机实测：`X-Tenant-Id: 16` 删租户 1 文档 9203 由 `{"code":200,"msg":"success"}` 收敛为 `{"code":404,"msg":"文档不存在：ID=9203"}` 且四表行数 1/1/1/1 零变化；本租户 `NONE` 仍 `code=200` 且四表归零；本租户 `PUBLISHED` 仍 `code=409` 文案逐字不变。**D4 仍未修，不在本次范围** |

---

## 三、建议优先级排序（供后续优化排期）

1. **P0（正确性/安全）**：补齐 A1 真库测试的 CI 触发方案（如 CI Job 起 PG 容器并传 `-Dit.pg=true`）；评估 C5 历史敏感信息彻底清除；D4 放行删除的孤儿向量竞态可用一次 `SELECT ... FOR UPDATE` 收敛（窗口极小，可排在 A1/C5 之后）。
2. **P1（工程质量）**：落地 B2 代码质量工具 + JaCoCo（可顺带满足 A2 覆盖率）；补齐 B1 路线图勾选态使其反映真实进度。
3. **P2（仓库卫生）**：处理 C1、C2、C3、C4 的归档与 `.gitignore` 规整。
4. **P3（后续规划）**：B3 CI/CD、B4 文档生成、B5 远期项按业务需要排期。

---

## 三.五、A2/B2/A3 实施结果（2026-09-12）

| 项 | 实施内容 | 验证结果 |
|----|---------|---------|
| A2/B2 | 根 pom.xml 新增 `quality` profile，绑定 `jacoco-maven-plugin`（prepare-agent / report / check，行覆盖率最低 0.30）与 `maven-checkstyle-plugin`（google_checks，`failOnViolation=false`，默认关闭仅 `-Pquality` 启用） | JaCoCo `prepare-agent` 已生效并生成 `jacoco.exec`(74948B)；Checkstyle 线上拉取依赖后审计 **0 violations**（`checkstyle-result.xml` 122KB 生成）。common 既有失败（AuditLogAspectTest 8 错误 / PasswordVerificationTest 1 失败）为基线问题，与本次改动无关 |
| A3 | 原 `company-rag-rag/.../MultiRetrieveIntegrationTest.java`（@Disabled 模板，因 rag 模块无 DB/Redis 依赖无法运行）迁移至 `company-rag-bootstrap/.../MultiRetrieveIntegrationIT.java` 并激活，保留 fullChain / withRerank / emptyResults 三用例 + contextLoads；`scripts/run-it.sh --all` 分支实际执行该 IT | bootstrap 完整上下文加载，**Tests run: 4, Failures: 0, Errors: 0, Skipped: 0** |

> 前置环境要求（已固化进 `run-it.sh --all`）：Redis 运行且 `REDIS_PASSWORD` 正确（否则 Redisson 连接失败）；`JWT_SECRET` 需注入强密钥（`application-dev.yml` 默认空串，`JwtSecurityValidator` 启动即校验）；本机 JDK17 旧版 Mockito self-attach 受限需加 `-DargLine="-Djdk.attach.allowAttachSelf=true"`。
>
> 提交：`3828d06`（已推送 gitee，github 443 待网络恢复后补推）。

---

## 四、附：本盘点涉及的证据位置

- 审计落库已闭环：`company-rag-tenant/src/main/java/com/company/rag/tenant/service/impl/TenantServiceImpl.java:409-411`
- PG 跳过的测试：`company-rag-rag/src/test/java/.../MultiRetrieveIntegrationTest.java`、`company-rag-tenant/src/test/java/.../AuditLogTenantIsolationIT.java`、`RlsIsolationTest.java`
- 路线图未落地项：`.gientech/docs/PRACTICE-ROADMAP.md`
- 历史审计 TODO 记录：`docs/superpowers/specs/2026-09-05-audit-log-persistence-design.md`
- 仓库卫生：`git status` / `.gitignore`
