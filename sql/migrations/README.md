# SQL 迁移脚本目录（结构变更的唯一 DBA 通道）

## 说明

本目录是本项目**唯一**的版本化结构变更通道。项目**不使用 Flyway**：

- `pom.xml` 已不再引入 `flyway-core` / `flyway-database-postgresql`；
- `application.yml` 已删除 `spring.flyway.*` 配置块（此前那些键因自动配置被排除而完全无效，属误导性配置）；
- 因此**不存在** `flyway_schema_history` 表，不能用它判断某个迁移是否已执行 —— 请用下方「验证执行结果」里的实际结构查询。

结构变更一共只有三条生效路径，各自职责不重叠：

| 路径 | 触发时机 | 适用场景 |
|------|---------|---------|
| `sql/init.sql` | postgres 容器首次初始化（`/docker-entrypoint-initdb.d`） | 全新库，一次建全量结构 |
| `SchemaMigrationConfig`（8 个 `ApplicationRunner`） | 应用每次启动 | 存量环境幂等补建表/列/索引/RLS，属**兜底** |
| 本目录 `V*.sql` | DBA 手工 | 兜底覆盖不到的部分：权限、属主相关 DDL、数据回填 |

> **`sql/` 根目录只有 `init.sql`、`initdb/`、`migrations/`、`seed-it.sql` 是生效脚本。**
> 历史上散落在 `sql/` 根下的 4 个脚本（`fix_set_tenant_id_function.sql`、
> `migrate_vector_store_to_uuid.sql`、`session-history-tables.sql`、
> `hybrid-search-schema-migration.sql`）已全部移入 `sql/_archive/`，**任何环境都不要执行**，
> 原因见 `sql/_archive/README.md`。其中 `migrate_vector_store_to_uuid.sql` 含
> `DROP TABLE vector_store CASCADE`，误跑会清空全部向量数据。

> 为什么两条自动路径不够：production 以非表属主的 `company_rag_app` 连接，DDL 会因 `must be owner` 被降级为 warn 而不落地。所以**生产环境的 V4~V7 必须由 DBA 以 superuser 手动执行**；执行完再跑一次 **V8** 把表属主转给 `company_rag_app`，此后启动兜底才会真正生效。

## 脚本列表

| 脚本 | 日期 | 作用范围 | 启动兜底是否覆盖 |
|------|------|---------|----------------|
| V1__fix_tenant_isolation_security.sql | 2026-08-10 | 实例级 + 全部 `tenant_*` | ❌ 必须手工 |
| V2__fix_database_query_tool_cross_tenant_access.sql | 2026-08-11 | 实例级授权 | ❌ 必须手工 |
| V3__init_platform_admin.sql | 2026-08-12 | `public`（admin 账号 + 默认租户） | ❌ 必须手工 |
| V4__rag_etl_pipeline.sql | 2026-09-16 | 全部 `tenant_*`（ETL 三处 DDL + 去重回填） | ✅ 部分，回填需手工 |
| V5__document_publish_approval.sql | 2026-10-19 | 全部 `tenant_*`（`publish_status` 列） | ✅ 是 |
| V6__document_approval_readability.sql | 2026-10-20 | 全部 `tenant_*`（审批两表 + 两列 + 部分唯一索引） | ✅ 是 |
| V7__workflow_definition.sql | 2026-10-27 | 全部 `tenant_*`（`workflow_definition` 表 + 两列） | ✅ 是 |
| V8__transfer_tenant_table_ownership.sql | 2026-11-05 | 全部 `tenant_*`（业务表属主 postgres → company_rag_app） | ❌ 必须手工（且只需执行一次） |
| V9__workflow_instance_idempotency_key.sql | 2026-11-27 | 全部 `tenant_*`（`workflow_instance` 幂等键列 + 部分唯一索引） | ✅ 是 |
| V10__harden_current_tenant_id.sql | 2026-12-01 | `public.current_tenant_id()` 空串加固 | ❌ 必须手工（存量库函数不会随 init.sql 更新） |

### V1__fix_tenant_isolation_security.sql

**用途**：多租户隔离安全修复脚本

**执行内容**：
1. 创建专用数据库用户 `company_rag_app`（非超级用户）
2. 授予 public schema 系统表权限
3. 为现有租户 schema 授权
4. 设置默认权限（未来创建的表自动授权）
5. 修复 RLS 策略（移除 postgres 后门，增加 WITH CHECK + FORCE RLS）

**注意事项**：
- 脚本第 3、4 部分会遍历所有 `tenant_*` 开头的 schema；还没有租户 schema 时这部分会跳过
- 脚本内含占位口令 `company_rag_app_password_change_me`，执行后**必须**改掉，并通过环境变量注入应用侧凭据，不落仓库

### V2__fix_database_query_tool_cross_tenant_access.sql

**用途**：修复 `DatabaseQueryTool` 用全局 JdbcTemplate 执行 LLM 生成 SQL 导致的跨租户读取。

**执行内容**：收回 `company_rag_app` 对其他租户 schema 的访问权限（应用层配合逻辑在 `DatabaseQueryTool`：强制租户上下文 + 自动加 schema 前缀 + 禁止显式指定 schema）。

### V3__init_platform_admin.sql

**用途**：创建唯一的平台超级管理员 `admin` 与默认租户 `tenant_default`，仅首次部署执行一次。

**注意事项**：脚本内 BCrypt 串对应默认口令 `admin123`，**首次登录后立即修改**。

### V4__rag_etl_pipeline.sql

**用途**：文档入库（ETL）健壮性改造，落地 Spec §5.3 的三处最小必要 DDL + `doc_chunk` 去重 + `vector_store` 回填 + 授权。

**注意事项**：
- 含去重与回填，**执行前务必 `pg_dump` 备份**
- 用 DO 循环作用于每个 `tenant_*` schema；RLS 会话变量统一复用 `sql/init.sql` 的 `current_tenant_id()`

### V5__document_publish_approval.sql

**用途**：为 `rag_document` 增加 `publish_status` 列，承载发布审批状态机。

与既有 `status`（ETL 进度 -1/0/1/2）语义完全解耦。六态取值：`NONE` / `PENDING_APPROVAL` / `PUBLISHING` / `PUBLISHED` / `REJECTED` / `EXPIRED`，与 `DocumentPublishService` 常量、`sql/init.sql` 注释一一对应。

### V6__document_approval_readability.sql

**用途**：为每个租户 schema 兜底创建 `workflow_instance` / `workflow_approval_task`；为 `workflow_approval_task` 增加 `decision_reason` / `document_id`；建「同一文档只允许一张待审批单」的部分唯一索引；免审模式历史回填（`status=2` 且 `publish_status=NONE` → `PUBLISHED`）。

### V7__workflow_definition.sql

**用途**：为每个租户 schema 创建 `workflow_definition`（含唯一索引 + RLS + policy + GRANT）；为 `workflow_instance` 增加 `origin_session_id` / `origin_user_id`。

**结构单一来源是 `company-rag-common` 的 `WorkflowDdl`**，本文件与它逐字段一致；改结构必须两边同步，否则启动兜底与手工通道会产生漂移。

## 全新环境部署顺序（推荐路径）

全新库必须严格按 1 → 2 → 3 → 4 走，**V1~V7 必须在应用首次启动之前跑完**（V3 例外，见第 2 步），
**V8 必须在应用首启之后跑**（它转移的是应用建出来的表）。

### 第 1 步：public 层初始化（自动）

postgres 容器首启时自动执行，不需要手工介入：

```
docker-entrypoint-initdb.d/00-init.sh
  └─ 渲染 ${RAG_DB_PASSWORD} → 执行 /opt/rag/init.sql
```

`sql/init.sql` 只建 **public 层**，产出：

- 扩展：`vector`、`pg_trgm`
- 系统表：`sys_tenant`、`sys_user`、`sys_user_tenant_rel`、`audit_log` + 索引 + `GRANT`
- 函数：`set_tenant_id()`、`current_tenant_id()`
- 种子：租户 `default`（**故意不预设 `schema_name`**）、`admin` / `admin123`
- 角色：`company_rag_app`（口令由 `00-init.sh` 从环境变量渲染）

> ⚠️ `sql/init.sql:83~263` 整段是 `/* 业务表模板开始 ... 结束 */` **注释块，不会执行**。
> 租户业务表（`rag_document` / `doc_chunk` / `vector_store` / `rag_session` / `workflow_*`）
> 及其 RLS 策略全部由第 3 步的应用代码落地，不要试图在 init.sql 里找它们。
>
> 手工部署时等价于：`psql -U postgres -d company_rag -f sql/init.sql`

### 第 2 步：V1~V7（DBA 手工，superuser）

必须用 **superuser**（`postgres`）连接，逐条执行，不要用通配符：

```bash
cd sql/migrations
psql -h localhost -U postgres -d company_rag -f V1__fix_tenant_isolation_security.sql
psql -h localhost -U postgres -d company_rag -f V2__fix_database_query_tool_cross_tenant_access.sql
# V3 见下方说明，全新环境建议跳过
psql -h localhost -U postgres -d company_rag -f V4__rag_etl_pipeline.sql
psql -h localhost -U postgres -d company_rag -f V5__document_publish_approval.sql
psql -h localhost -U postgres -d company_rag -f V6__document_approval_readability.sql
psql -h localhost -U postgres -d company_rag -f V7__workflow_definition.sql
psql -h localhost -U postgres -d company_rag -f V10__harden_current_tenant_id.sql
```

顺序不能调换，尤其注意：

- **V2 必须在应用首次启动之前**。它的 DO 循环遍历 `tenant_%` schema，收回 `company_rag_app` 的
  表级权限、只重授 `USAGE`。全新库此时还没有任何租户 schema，所以是 no-op；
  一旦应用建完 schema 再跑 V2，会直接剥掉所有表权限（RLS 无法单独生效），全站 `permission denied`。
- **V1 的占位口令** `company_rag_app_password_change_me` 必须改成与 `.env` 中
  `POSTGRES_PASSWORD` 一致的值，否则应用连不上。
- **V3 在全新环境建议跳过**。它创建的 `tenant_code='tenant_default'` 与 `sql/init.sql` 已建的
  `tenant_code='default'` 是**两个不同租户**，且 V3 预设了 `schema_name`，会让
  `tenantSchemaInitializer` 判定"已初始化"而跳过建表。详见下方「已知缺口」第 2 点。
  V3 的 admin 账号与关联关系 `init.sql` 已建，跳过不影响登录。
  V4~V7 不依赖 V3，可正常执行。

### 第 3 步：启动应用（自动建租户 schema）

应用启动后按顺序发生：

1. `CompanyRagApplication#tenantSchemaInitializer` 遍历 `sys_tenant`，对 **`schema_name` 为空**的租户
   调用 `TenantServiceImpl.createTenantSchema()`：建 schema → 业务表 → 索引 → RLS 策略 → `GRANT`
   → 全文检索（`content_tsv` + GIN + 触发器 + trgm）→ 回写 `schema_name`。
2. `SchemaMigrationConfig` 的 8 个 `ApplicationRunner` 幂等兜底，补建 V4~V7 覆盖的表/列/索引。

验证：日志出现 `租户 [default] Schema 初始化成功`，且 `sys_tenant.schema_name` 已回写为 `tenant_default`。

### 第 4 步：V8 转移表属主（DBA 手工，superuser）

应用首启建完租户 schema 后执行一次：

```bash
psql -h localhost -U postgres -d company_rag -f V8__transfer_tenant_table_ownership.sql
```

把 `tenant_*` 下业务表的属主从 `postgres` 转给 `company_rag_app`，
此后 `SchemaMigrationConfig` 的 DDL 才能真正落地（否则永久降级为 warn）。
执行完重启应用，日志中的「无表属主权限，跳过 DDL」告警应归零。

> 存量环境（已有租户 schema）同样只需跑一次 V8，不必重跑 V1~V7。
> 全新环境若第 3 步应用自建 schema，属主本就是 `company_rag_app`，V8 会是 no-op（幂等）。

### 第 5 步：跳过 `sql/_archive/`

`sql/_archive/` 下 4 个脚本全部废弃，新环境**不要执行**，说明见 `sql/_archive/README.md`。
`sql/seed-it.sql` 只供 `scripts/run-it.sh --seed` 的 IT 回归使用，生产环境不执行。

## 执行顺序（存量环境增量迁移）

已部署环境新增迁移时，按版本号严格递增，且只在确认未执行过时执行：

```bash
# 逐条执行，不要用通配符一次性跑完
psql -h localhost -U postgres -d company_rag -f V1__fix_tenant_isolation_security.sql
psql -h localhost -U postgres -d company_rag -f V2__fix_database_query_tool_cross_tenant_access.sql
# ... 依此类推到 V7
# V8 在应用首启建完租户 schema 后执行一次
psql -h localhost -U postgres -d company_rag -f V8__transfer_tenant_table_ownership.sql
# V10 加固 current_tenant_id()，存量库必须手工执行（init.sql 不会自动重跑）
psql -h localhost -U postgres -d company_rag -f V10__harden_current_tenant_id.sql
```

## 验证执行结果

没有执行流水表，只能查实际结构：

```sql
-- V1/V2：专用用户与 RLS 策略
SELECT rolname, rolsuper, rolcreaterole, rolcreatedb
FROM pg_catalog.pg_roles
WHERE rolname = 'company_rag_app';

SELECT schemaname, tablename, policyname, qual
FROM pg_policies
WHERE policyname LIKE 'tenant_isolation_%'
ORDER BY schemaname, tablename;

-- V3：admin 账号与默认租户
SELECT username, role, status FROM public.sys_user WHERE username = 'admin';

-- V4~V7：租户 schema 内的列与表
SELECT n.nspname, c.relname, a.attname
FROM pg_attribute a
JOIN pg_class c ON c.oid = a.attrelid
JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname LIKE 'tenant_%'
  AND ((c.relname = 'rag_document' AND a.attname = 'publish_status')
    OR (c.relname = 'workflow_approval_task' AND a.attname IN ('decision_reason','document_id'))
    OR (c.relname = 'workflow_instance' AND a.attname IN ('origin_session_id','origin_user_id')))
ORDER BY 1, 2, 3;

SELECT n.nspname, c.relname
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname LIKE 'tenant_%'
  AND c.relname IN ('workflow_definition','workflow_instance','workflow_approval_task')
ORDER BY 1, 2;

-- V8：所有租户业务表属主应为 company_rag_app（应返回 0 行）
SELECT n.nspname, c.relname, pg_get_userbyid(c.relowner) AS owner
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname LIKE 'tenant\_%'
  AND c.relkind = 'r'
  AND pg_get_userbyid(c.relowner) <> 'company_rag_app';

-- V10：函数体应包含 NULLIF（返回 1 行）
SELECT pg_get_functiondef('public.current_tenant_id()'::regprocedure) LIKE '%NULLIF%' AS hardened
FROM pg_proc LIMIT 1;
-- 或直接实测空串折 0（期望返回 0，不报错）
SET app.tenant_id = '';
SELECT current_tenant_id();
RESET app.tenant_id;
```

## 已知缺口（全新环境会踩，尚未修复）

以下三点在按上述顺序部署时已确认存在，暂未改动代码/脚本，部署时需人工留意：

### 1. 租户 schema 属主（V8 已解决，全新环境仍需执行一次）

`sql/init.sql` 只给了库级 `GRANT CREATE, CONNECT ON DATABASE company_rag TO company_rag_app`。
应用自己 `CREATE SCHEMA` 的租户 schema 属主就是 `company_rag_app`，无影响；
但 **V3 手工建的 `tenant_tenant_default`、以及任何由 superuser 执行 V4~V7 补建过表的 schema，
表属主都是 `postgres`**，应用后续对该表的
`CREATE INDEX` / `ALTER TABLE ... ENABLE ROW LEVEL SECURITY` / `ADD COLUMN` 会被降级为 warn
（`must be owner of table`），`SchemaMigrationConfig` 的 DDL 不落地。

**V8__transfer_tenant_table_ownership.sql 专门解决这一点**，在应用首启建完租户 schema 之后跑一次即可：

```bash
psql -h localhost -U postgres -d company_rag -f V8__transfer_tenant_table_ownership.sql
```

它只转移 `tenant_*` 下普通表（`relkind='r'`）的属主，且跳过已经是 `company_rag_app` 的表，可重复执行。
索引与 `BIGSERIAL` 的 owned sequence 会随 `ALTER TABLE ... OWNER TO` 自动转移，无需单独处理。

安全性说明：所有租户表的 RLS 均为 `ENABLE` + `FORCE`，`FORCE` 语义即"连表属主也受策略约束"，
因此转移属主不会削弱行级隔离（实测转属主后不设 `app.tenant_id` 查各表均返回 0 行）。
应用账号仍非 superuser、无 `bypassrls`，权限模型不变。

### 2. V3 与 `sql/init.sql` 造出两个不同的默认租户

| 来源 | `tenant_code` | 推导出的 schema |
|------|--------------|----------------|
| `sql/init.sql:277` | `default` | `tenant_default` |
| `V3:28` | `tenant_default` | `tenant_tenant_default` |

两者并存，admin 被关联两次，`AuthController` 取 `tenantIds.get(0)` 落到 `default`。
同时 V3 的 `INSERT INTO sys_tenant` 显式写了 `schema_name='tenant_tenant_default'`，
会让 `tenantSchemaInitializer` 判定"已初始化"而跳过建表，该租户 schema 下业务表全部缺失。

规避：全新环境**不执行 V3 的第 2、3 节**（`init.sql` 已建 `default` 租户并完成 admin 关联），
只执行 V3 的第 1 节创建 admin（`init.sql` 也已建，实际可整体跳过 V3）。

### 3. `sys_user.tenant_id` 与 V3 的 INSERT 不兼容

`sql/init.sql:45` 定义 `tenant_id BIGINT NOT NULL REFERENCES sys_tenant(id)`，
而 `V3:13` 的 `INSERT INTO sys_user` 不含该列。当前不报错纯粹因为 `init.sql` 已先插入 `admin`，
V3 的 `WHERE NOT EXISTS` 命中跳过 —— 靠巧合而非设计。若单独跑 V3（例如跳过 init.sql 的库），
会直接 `null value in column "tenant_id" violates not-null constraint`。

### 4. `publish_status` 回填 runner 在无租户身份下静默更新 0 行（暂缓，已留痕）

`SchemaMigrationConfig.java:431` 的 `migratePublishStatusBackfill()` 用裸 `jdbcTemplate.update`
执行 `UPDATE <schema>.rag_document SET publish_status='PUBLISHED' WHERE status=2 AND publish_status='NONE'`，
执行前未 SET `app.tenant_id`。所有 `tenant_*` 的 `rag_document` 均为 `FORCE RLS=true` +
策略 `tenant_id = current_tenant_id()`；未设租户身份时函数返回 0，实测该 UPDATE **更新 0 行且不报错**，
而代码只在 `updated > 0` 时打 info，运维完全看不出回填失败。

**当前影响为零**：2026-12-01 实测 8 个租户 schema 中 `status=2 AND publish_status='NONE'` 存量全为 0 条。
真正会踩的场景是老库升级（`publish_status` 列上线前入库的文档）或从备份恢复的历史库——
这类文档会永远卡在 `NONE`，在新发布态判定下被当成「未发布」，检索可见性倒退。

**触发时按此方案修复**（代码内已写同款注释）：

1. schema → tenant_id 用 `SELECT id FROM public.sys_tenant WHERE schema_name = ?`。
   **不要**用 `tenant_code` 拼 `'tenant_' + tenant_code` 反推——实测 `tenant_code='HufuInSky'`
   对应 `schema_name='tenant_hufuinsky'`，大小写不一致，拼出来查不到。
2. 用 `jdbcTemplate.execute(ConnectionCallback)` 保证 SET 与 UPDATE 同连接：
   `SET app.tenant_id = <id>` → UPDATE → finally `SET app.tenant_id = 0`。
   不用 `RESET`（会留下空串，见 V10）；bootstrap 模块未引入 `TransactionTemplate`，
   为这一处引入事务管理器不划算，沿用 P1 的显式置 0 模式。
3. `sys_tenant.schema_name` 为 NULL 或查不到映射的 schema（如测试残留）应 `log.warn` 后跳过，
   保持该 runner 的 `ALWAYS_WARN` 策略语义，不中断启动。
4. 测试同步改造：`SchemaMigrationRunnerCoverageTest` 现 stub 的是 `jdbcTemplate.update(anyString())`，
   需改 mock `execute(ConnectionCallback)`，并新增断言：SET 的 id 与 schema 匹配、finally 有置 0、
   查不到映射时 warn 不中断。

留痕提交：`ff4bd6c`（P1/P0 加固）、`86514ff`（k8s 路径同步）。

## 新增迁移的规矩

1. 版本号只增不减，命名 `V<n>__<snake_case 描述>.sql`，一个文件只做一件事。
2. 必须幂等：`CREATE TABLE IF NOT EXISTS` / `ADD COLUMN IF NOT EXISTS` / `CREATE INDEX IF NOT EXISTS`，允许重复执行。
3. 作用于租户 schema 时用 DO 循环遍历 `tenant_%`，不要写死单个 schema。
4. 需要与启动兜底共存时，同步修改 `SchemaMigrationConfig`（或 `WorkflowDdl`），保证两条路径 DDL 一致。
5. 在本 README 的脚本列表表格补一行，并在 `deploy-log.md` 部署清单登记。

## 回滚方法

```sql
-- V1：删除专用用户（谨慎，会连带其 owning 对象）
DROP USER IF EXISTS company_rag_app;
-- RLS 策略需按执行前备份手工还原
```

**执行重要迁移前先备份**：

```bash
pg_dump -h localhost -U postgres -d company_rag -f backup_$(date +%Y%m%d).sql
psql -h localhost -U postgres -d company_rag -f backup_20260810.sql   # 恢复
```
