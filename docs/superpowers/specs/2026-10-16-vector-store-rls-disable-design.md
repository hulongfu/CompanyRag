# vector_store 误启 RLS 导致非属主角色检索恒空 修复设计 v1.0

> 日期：2026-10-16
> 类型：设计方案（Design Spec）
> 状态：已实施（见 §5 执行结果）
> 范围：修复 `vector_store` 表被误置于「RLS 已启用 + 零策略」状态，导致非属主角色（生产应用用户 `company_rag_app`）检索恒返回 0 行的缺陷。仅调整该表的 RLS 开关，不改检索器、不改策略语义、不改 schema 隔离机制。
> 发现来源：`2026-10-15-chinese-keyword-retrieval-fix` 集成验证轮（`KeywordRetrievalWiringIT`）附带暴露。

---

## 1. 问题与根因

### 1.1 现象

用生产应用用户 `company_rag_app`（非 superuser、无 `bypassrls`）连真库，对 `vector_store` 的任意 `SELECT` 恒返回 0 行，且不报错；换表属主 `postgres`（superuser，绕过 RLS）执行同一条 SQL 正常返回数据。

即：混合检索的全文路与向量路在真实部署身份下**静默返回空结果集**，无任何异常日志。

### 1.2 真机实测证据（2026-10-16，只读探针 + 事务内回滚，未改任何业务表）

| # | 探针 | 结果 | 结论 |
|---|---|---|---|
| P1 | `pg_tables.rowsecurity`（8 个租户 schema 的 `vector_store`） | 7 个为 `t`，仅 `tenant_hufuinsky` 为 `f` | RLS 处于启用态，且各 schema 状态不一致 |
| P2 | `pg_class.relforcerowsecurity` | 上述 7 个全为 `t` | 连属主也会被 RLS 过滤（`FORCE`） |
| P3 | `pg_policies WHERE tablename='vector_store'` | **0 条策略** | 「RLS 开 + 无策略」= 对非特权角色拒绝所有行 |
| P4 | `pg_roles` | `postgres`=superuser+bypassrls；`company_rag_app`=均无 | 本地用 postgres 跑一切正常，掩盖了缺陷 |
| P5 | `company_rag_app` 身份 `count(*) FROM <7个schema>.vector_store` | 全为 `0`；`tenant_hufuinsky`（rls=f）返回 574 | 唯一 rls=f 的 schema 正常，其余全空 |
| P6 | `company_rag_app` 身份同一条 ILIKE：`tenant_hufuinsky`=2 行、`tenant_hufu_tenant`=0 行 | 同库同角色同授权，只差 RLS 开关 | 排除授权/数据因素，锁定 RLS |
| P7 | 临时 schema `rls_probe` 复刻「ENABLE+FORCE+零策略」→ disable → drop | disable 前 `count=0`，`DISABLE ROW LEVEL SECURITY` 后 `count=1` | 正向证明 disable 恢复可见性；探针 schema 已清理 |
| P8 | 事务内对 `tenant_default.vector_store` 试 `DISABLE` 后 `ROLLBACK` | 回滚后 `relrowsecurity` 仍为 `t` | 修复动作可回滚、无持久副作用 |

### 1.3 根因

`vector_store` 的设计隔离机制是 **Schema 隔离，不使用 RLS**。两处代码注释明确记录：

- `V1__fix_tenant_isolation_security.sql` L121：「vector_store 表仅依赖 Schema 隔离，不使用 RLS」——原因是 `PgVectorStore` 经 `TenantAwareJdbcTemplate` 直连 JDBC，不经过 MyBatis 拦截器设置 `app.tenant_id`，若强加 `tenant_id = current_tenant_id()` 策略会因 `current_tenant_id()=0` 造成跨租户泄露 + 旧数据不可见。
- `TenantServiceImpl.createTenantSchema` L115 同样注明「vector_store 不使用 RLS」。

但 V1 迁移只做了 `DROP POLICY IF EXISTS tenant_isolation_vector`，**从未 `DISABLE ROW LEVEL SECURITY`**。历史某次操作（早于 V1、仓库内无对应脚本）对这 7 张表执行过 `ENABLE/FORCE ROW LEVEL SECURITY`，V1 删掉了策略却留下了 RLS 开关。删策略后表落入「RLS 启用 + 无策略」状态——PostgreSQL 语义下，非特权角色看不到任何行。

因本地/CI 用 superuser 连接，缺陷被长期掩盖；`k8s/configmap.yaml` 的生产值是 `company_rag_app`，故真实部署会命中。

### 1.4 影响面

- **正确性**：生产身份下向量检索 + 全文检索整体失效（三路召回只剩不查 `vector_store` 的？否——向量路同样查 `vector_store`，故三路全空）。
- **安全**：这不是"多了一层保护"。删策略后 RLS 不提供任何跨租户隔离（跨租户隔离由 schema 隔离 + 应用层 `TenantSqlHelper` 白名单 + V2 的 schema USAGE 授权承担），它只是把表对应用用户彻底封死。
- **一致性**：`tenant_hufuinsky` 与其他 7 个状态不一致，说明该漂移是环境级、非代码级。

---

## 2. 方案

### 2.1 核心决策：`DISABLE ROW LEVEL SECURITY`（对齐既定设计意图）

对每个租户 schema 的 `vector_store` 执行：

```sql
ALTER TABLE <schema>.vector_store DISABLE ROW LEVEL SECURITY;
-- relforcerowsecurity 是独立标志，disable RLS 后它仍残留为 t（见 P8 实测：disable 后 force=t）
-- 但 RLS 主开关关闭时 force 不生效；为消除状态歧义，可选一并 NO FORCE（同样可回滚）
```

**为什么不改为「补一条正确的 RLS 策略」**：`PgVectorStore` 走 `TenantAwareJdbcTemplate`，只设 `search_path` 不设 `app.tenant_id` GUC，`current_tenant_id()` 恒为 0；且 `vector_store.tenant_id` 列已被 V1 主动 DROP。补策略需要先在向量写入/查询链路设置 GUC 并恢复 tenant_id 列——牵动 PgVectorStore 与 ETL，属大改，且与既定「schema 隔离」架构相悖。列为**范围外**。

### 2.2 落地位置（三处，全部幂等）

| 位置 | 作用 | 机制 |
|---|---|---|
| `SchemaMigrationConfig` 新增 `ApplicationRunner` | 修复**存量** 7 个 schema | 复用 `forAllTenantSchemas`，per-schema try/catch，对齐现有 5 个 runner 范式 |
| `TenantServiceImpl.createTenantSchema` RLS 段 | 保证**新建** schema 不再复发 | 在该表 DDL 后补 `DISABLE ROW LEVEL SECURITY` |
| `V1__fix_tenant_isolation_security.sql`（存档副本，两份目录同步） | 未来真正启用 Flyway 时自愈 | 在 `DROP POLICY ... vector_store` 后补 `DISABLE ROW LEVEL SECURITY` |

> 说明：Flyway 当前被 `exclude` 不生效（见 `db/migration/README.md`），故存量修复必须靠 `ApplicationRunner`，V1 补写只是防未来启用后再次遗漏。

### 2.3 幂等与可回滚

- `ALTER TABLE ... DISABLE ROW LEVEL SECURITY` 对已 disable 的表是 no-op，可重复执行。
- 全部动作在单条 DDL 内、可被事务回滚（P8 已证）。
- runner 采用「失败不中断、不抛出」，与现有迁移一致，避免启动失败。

### 2.4 验证策略

1. **窄单测**：`SchemaMigrationConfig` 新增 runner 的 SQL 文本断言（若抽为可测方法）；`TenantServiceImpl` 建 schema SQL 断言含 `vector_store ... DISABLE ROW LEVEL SECURITY`。
2. **真机 IT（决定性）**：扩展 `KeywordRetrievalWiringIT`——用 `company_rag_app` 身份（或断言当前连接非 superuser 时）验证中文全文路召回 > 0。当前该 IT 用 postgres 身份跑会掩盖缺陷，需专门用应用用户跑一次。
3. **手工真机验收**（psql，只读计数）：disable 前后对 7 个 schema 各跑 `count(*)`，预期从 0 变为非 0。

---

## 3. 风险点（数据库 / 权限 / 安全）

- **[高] 这是放宽权限的操作**：disable 后 `company_rag_app` 能 `SELECT` 所有已授权 schema 的 `vector_store`。但须澄清：跨租户防护**从来不是靠这层 RLS**（删策略后它已不提供任何过滤，只是全封）。真正的跨租户防护是：① schema 隔离 + 全限定表名；② `TenantSqlHelper`/`TenantSqlParser` 的 schema 白名单；③ `DatabaseQueryTool` 在租户连接上执行。disable 只是让"本租户正常读自己的表"重新可用。**必须在评审中确认这三层仍完好**再放行。
- **[中] 存量脚本执行需 superuser**：`ALTER TABLE` 需表属主或 superuser；启动 runner 用的连接用户须有权限。本地是 postgres 可跑；生产若应用用户无 DDL 权限，runner 会 per-schema 失败并记 error（不中断启动），此时需 DBA 手工执行等价 SQL。
- **[中] 状态不一致**：`tenant_hufuinsky` 已是 rls=f，runner 对其为 no-op，安全。但要防止误判"它不需要处理"。
- **[低] `relforcerowsecurity` 残留**：disable 主开关后 force 不生效，但残留标志可能让后续运维误读状态；可选补 `NO FORCE ROW LEVEL SECURITY` 彻底归零。

---

## 4. 不做的事（范围外）

- 不给 `vector_store` 补 RLS 策略（见 §2.1）。
- 不改 `FullTextRetriever`/`FuzzyRetriever`/向量路代码。
- 不启用 Flyway。
- 不动 `rag_document`/`doc_chunk`/`rag_session` 等业务表的 RLS（它们策略齐全、工作正常）。

---

## 5. 执行结果（2026-10-16 实施回填）

### 5.1 落地的三处改动

| 位置 | 改动 | 作用 |
|---|---|---|
| `SchemaMigrationConfig.migrateVectorStoreDisableRls()` | 新增 `ApplicationRunner`，复用 `forAllTenantSchemas` 遍历 `tenant_%`，对 `vector_store` 执行 `DISABLE ROW LEVEL SECURITY` + `NO FORCE ROW LEVEL SECURITY` | 修复存量 schema（当前唯一的迁移通道） |
| `V1__fix_tenant_isolation_security.sql`（`sql/migrations` 与 `db/migration` 两份同步，md5 一致） | 原 `DROP POLICY` 后补 `DISABLE` + `NO FORCE` | 未来启用 Flyway 时不再重犯「只删策略不关 RLS」 |
| `TenantServiceImpl.createTenantSchema` | 建 schema 的 RLS 段由注释改为显式 `ALTER TABLE %1$s.vector_store DISABLE ROW LEVEL SECURITY` | 新租户模板自证意图，防后续脚本误启 |

三处均为幂等操作（对已关闭的表是 no-op），runner 沿用现有「per-schema catch + log.error，不中断启动」语义。

### 5.2 红灯证据（修复前）

`KeywordRetrievalWiringIT` 新增 2 条用例，均在修复前精确转红：

- `vectorStoreTablesDoNotHaveRlsEnabled`：列出 7 个启用 RLS 的 schema
  （`tenant_concurrent_test_1/2/3`、`tenant_default`、`tenant_hufu_tenant`、
  `tenant_test_api_tenant`、`tenant_test_company`），仅 `tenant_hufuinsky` 幸免。
- `applicationDatabaseUserCanReadVectorStoreRows`：以 `company_rag_app`（非 superuser、
  无 bypassrls）实读 `tenant_hufu_tenant.vector_store` → `实际=0`。
  凭据走 `RAG_APP_DB_USER`/`RAG_APP_DB_PASSWORD` 环境变量，未提供时 `Assumptions` 跳过，
  不硬编码口令。

### 5.3 绿灯证据（修复后）

- `KeywordRetrievalWiringIT`：`Tests run: 8, Failures: 0, Errors: 0` / `BUILD SUCCESS`
- 合并 `MultiRetrieveIntegrationIT`：`Tests run: 12, Failures: 0, Errors: 0` / `BUILD SUCCESS`
- `pg_class` 复查：8 个 schema 的 `vector_store` 全部 `relrowsecurity=f` + `relforcerowsecurity=f`
- 应用用户实读行数（修复前恒为 0）：
  `tenant_default=216`、`tenant_hufu_tenant=425`、`tenant_test_company=889`、`tenant_hufuinsky=574`
- `TenantServiceImplSchemaTest`：`Tests run: 15, Failures: 0` / `BUILD SUCCESS`

### 5.4 执行期偏差

1. **§2.4 的窄单测未单独新增**：runner 的 SQL 是内联拼接、无纯函数出口，为其抽方法属于为测而改；
   改由真机 IT 的两条断言覆盖（元数据不变量 + 应用用户实读），验证强度更高。
2. **`NO FORCE ROW LEVEL SECURITY` 由「可选」升级为「必做」**：首轮只加 `DISABLE` 后
   `relforcerowsecurity` 仍残留 `t`（正是 §3 列为低风险的项），与 V1 的目标状态不一致，
   故 runner 补齐，使 `pg_class` 两项标志统一归零。
3. **`TenantServiceImpl` 采用显式 DISABLE 而非仅补注释**：注释无法阻止外部脚本误启，
   显式语句才能让新租户模板自证意图。
4. **应用用户凭据不落盘**：§2.4 只要求「用 `company_rag_app` 身份验证」，未指定凭据来源。
   IT 采用纯环境变量注入 `RAG_APP_DB_USER`/`RAG_APP_DB_PASSWORD`，未提供时 `Assumptions` 跳过，
   避免把口令写进测试代码（铁律 5）。凭据由操作者从部署环境提供，首轮误用 postgres 口令时以
   `password authentication failed` 明确报错，未产生静默跳过。

### 5.5 生产身份复测（2026-10-16 补测，§3/§5.5 风险由推测转为实证）

用 `company_rag_app`（非 superuser、`rolsuper=f`、`rolbypassrls=f`）作为
`spring.datasource` 主连接用户跑完整 bootstrap 上下文：

- `Tests run: 12, Failures: 0, Errors: 0` / `BUILD SUCCESS`
  （`KeywordRetrievalWiringIT` 8 条 + `MultiRetrieveIntegrationIT` 4 条）
- `pg_class` 复查：8 个 schema 的 `vector_store` 全部 `relrowsecurity=f` + `relforcerowsecurity=f`。

**[已证实] runner 在生产身份下必然失败**：直接以 `company_rag_app` 执行修复 DDL 得到

```
ERROR:  must be owner of table vector_store
```

`vector_store` 的属主是 `postgres`（`pg_get_userbyid(relowner)` 全部为 `postgres`），
故 §3 的「[中] 存量脚本执行需 superuser」不是理论风险而是**必然发生**：
生产用 `company_rag_app` 启动时，runner 会对每个 schema 记 `log.error` 后继续，
**启动成功 ≠ 修复生效**。本次 IT 全绿是因为 RLS 状态已由 superuser 连接提前修好并持久化在库中。

**结论与处置建议**（未实施，待裁决）：
1. 存量修复必须由 superuser/DBA 执行一次（等价 SQL 见 §2.1），不能依赖应用启动自愈；
2. 部署清单应加入只读复查：
   `SELECT n.nspname, c.relrowsecurity FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE c.relname='vector_store' AND c.relrowsecurity;`
   返回 0 行才算通过；
3. 若要 runner 自愈可用，需给应用用户授予对 `vector_store` 的属主/DDL 权限——这会扩大生产权限面，
   与最小权限原则冲突，不建议。

### 5.6 本地验证环境注意事项

- 容器内 `pg_hba.conf` 对 `local`/`127.0.0.1` 配的是 **`trust`**，仅对非本地网段用
  `scram-sha-256`。因此**在容器内用 `psql -h localhost` 验证密码是无效的**（密码被忽略，
  任意密码都能连），必须走宿主机映射端口（`-p 5433`）才命中真实认证路径。
- 根目录 `.env` 原先存在两处会使自动化踩坑的写法，**已于 2026-10-16 修复**：
  1. 用 `;` 作注释前缀（`; POSTGRES_USER=postgres`）。bash `source` 与多数 dotenv 解析器
     只认 `#`，会直接语法报错 → 已改为 `#` 注释并保留历史值备查；
  2. 生效行用户与口令不匹配（`postgres` 仍是旧密码，`company_rag_app` 才是新密码）
     → 已切到 `POSTGRES_USER=company_rag_app`，口令沿用 `.env` 中原有的应用用户口令
     （与 `k8s/configmap.yaml` 的生产身份一致，本文件不重复记录明文）。`postgres` 口令
     保留在 `.env` 注释中，仅供需要表属主权限的 DDL 运维（见 §5.5）使用。
- 修复后实测：`set -a && . ./.env` 通过；走宿主机 5433 端口以 `.env` 凭据连接得到
  `company_rag_app|f|f`（非 superuser、无 bypassrls）；完全依赖 `.env` 不额外注入变量，
  `Tests run: 12, Failures: 0, Errors: 0` / `BUILD SUCCESS`。
- `.env` 在 `.gitignore` 内、未被 git 跟踪，故本次改动不进入版本库；`.env.example`
  原本就是正确写法（`#` 注释 + `company_rag_app`），无需同步。

### 5.7 其他遗留

- **[低] 本次未回归 `AuditLogTableStructTest`**：该用例在基线（`git stash` 后）同样失败，
  断言 `@TableName` 应为 `public.audit_log` 而实际为 `audit_log`，与本任务无关，另案处理。
