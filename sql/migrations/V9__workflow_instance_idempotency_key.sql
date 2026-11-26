-- ================================================
-- 工作流启动幂等键 - 数据库迁移 V9
-- 目的：
--   为 workflow_instance 增加 idempotency_key 列 + 部分唯一索引，
--   防止客户端重试 POST /api/workflow/{graphId}/start 时重复创建实例（runbook 6.1 第 11 条）。
-- 日期：2026-11-27
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径是应用启动 runner SchemaMigrationConfig.migrateWorkflowTables（渲染 WorkflowDdl）。
--   但 production 以非属主 company_rag_app 启动时，DDL 会因 must be owner 被降级为 warn，
--   结构不会落地 —— 因此【生产环境必须由 DBA 以 superuser 手动执行本文件】。
--
-- 结构单一来源：company-rag-common 模块 constant.WorkflowDdl（本文件与它逐字段一致）。
-- ADD COLUMN IF NOT EXISTS / CREATE ... IF NOT EXISTS 保证重复执行幂等。
--
-- 部分唯一索引（WHERE idempotency_key IS NOT NULL）：未携带幂等键的启动列为 NULL，
-- Postgres 默认不约束 NULL，保持「每次一条新实例」的原语义。
-- ================================================

DO $$
DECLARE
    schema_record RECORD;
BEGIN
    FOR schema_record IN
        SELECT schema_name
        FROM information_schema.schemata
        WHERE schema_name LIKE 'tenant_%'
    LOOP
        EXECUTE format('ALTER TABLE %1$I.workflow_instance ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128)', schema_record.schema_name);
        EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_inst_idempotency ON %1$I.workflow_instance (idempotency_key) WHERE idempotency_key IS NOT NULL', schema_record.schema_name);
    END LOOP;
END $$;
