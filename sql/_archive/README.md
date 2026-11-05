# SQL 历史存档（禁止执行）

本目录下的脚本**全部已废弃**，仅作历史记录与问题溯源参考，**任何环境下都不要执行**。

它们不在任何自动化路径中（compose initdb、`k8s/initdb-configmap.yaml`、`SchemaMigrationConfig`、
`scripts/run-it.sh` 均不引用），把它们留在这里的唯一目的是保留"当初为什么这么改"的上下文。

## 为什么废弃

| 脚本 | 废弃原因 | 现行替代 |
|------|---------|---------|
| `fix_set_tenant_id_function.sql` | 修的是 `set_tenant_id()` 函数从 `SET LOCAL` 改 `SET`。全仓已无 Java 代码调用该函数（`TenantSchemaInterceptor` 直接执行 `SET app.tenant_id`），存量库也已修复 | `TenantSchemaInterceptor` 直接 `SET app.tenant_id` |
| `migrate_vector_store_to_uuid.sql` | 首句 `DROP TABLE IF EXISTS vector_store CASCADE`，**执行即毁数据**；且假设 `id` 是 `BIGSERIAL` 需改 UUID，而 `sql/init.sql` 建表时已是 `id UUID` | `sql/init.sql` 的 `vector_store` 定义 |
| `session-history-tables.sql` | 无 schema 限定，单独执行会把租户表建到 `public`；文件头自述"已废弃，不要单独执行" | `TenantServiceImpl.createTenantSchema()` 逐租户建表 |
| `hybrid-search-schema-migration.sql` | 无 schema 限定，同样会落到 `public`；且未用 `IF NOT EXISTS`，重复执行报错 | `TenantServiceImpl.createTenantSchema()` 第 4 步（`content_tsv` + GIN + 触发器 + trgm） |

## 现行脚本在哪里

- `sql/init.sql` — 全新库 public 层初始化（compose / K8s 自动执行）
- `sql/initdb/00-init.sh` — 渲染 `init.sql` 中的口令占位符
- `sql/migrations/V1..V7` — 版本化结构变更，DBA 手工执行，顺序见 `sql/migrations/README.md`
- `sql/seed-it.sql` — 仅 `scripts/run-it.sh --seed` 的 IT 种子数据

完整部署顺序见 `sql/migrations/README.md` 的「全新环境部署顺序」章节。