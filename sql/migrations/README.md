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

> 为什么两条自动路径不够：production 以非表属主的 `company_rag_app` 连接，DDL 会因 `must be owner` 被降级为 warn 而不落地。所以**生产环境的 V4~V7 必须由 DBA 以 superuser 手动执行**。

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

## 执行顺序

按版本号严格递增，且只在确认未执行过时执行：

```bash
# 逐条执行，不要用通配符一次性跑完
psql -h localhost -U postgres -d company_rag -f V1__fix_tenant_isolation_security.sql
psql -h localhost -U postgres -d company_rag -f V2__fix_database_query_tool_cross_tenant_access.sql
# ... 依此类推到 V7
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
```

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
