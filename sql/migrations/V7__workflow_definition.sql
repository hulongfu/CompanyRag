-- ================================================
-- Agent 可选工作流（定义表 + 发起人回传列）- 数据库迁移 V7
-- 目的：
--   1. 为每个租户 schema 创建 workflow_definition 表（含唯一索引 + RLS + policy + GRANT）
--   2. 为 workflow_instance 增加 origin_session_id / origin_user_id 两列（审批完成后回写发起人会话）
-- 日期：2026-10-27
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径是应用启动 runner SchemaMigrationConfig.migrateWorkflowTables（渲染 WorkflowDdl）。
--   但 production 以非属主 company_rag_app 启动时，DDL 会因 must be owner 被降级为 warn，
--   结构不会落地 —— 因此【生产环境必须由 DBA 以 superuser 手动执行本文件】，
--   否则工作流定义接口会报 relation does not exist（该依赖已写入 deploy-log.md 部署清单）。
--
-- 结构单一来源：company-rag-common 模块 constant.WorkflowDdl（本文件与它逐字段一致，
--   由 WorkflowDdlTest.initSqlAndV7MigrationContainEveryTemplateColumn 机器守卫）。
-- ADD COLUMN IF NOT EXISTS / CREATE ... IF NOT EXISTS 保证重复执行幂等。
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
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.workflow_definition (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                graph_id VARCHAR(128) NOT NULL,
                name VARCHAR(255) NOT NULL,
                description VARCHAR(1000),
                input_schema TEXT,
                spec_json TEXT NOT NULL,
                status VARCHAR(32) NOT NULL,
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            )', schema_record.schema_name);
        EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_def_graph_id ON %1$I.workflow_definition (graph_id)', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128)', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_definition ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_definition FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_wf_definition ON %1$I.workflow_definition', schema_record.schema_name);
        EXECUTE format('CREATE POLICY tenant_isolation_wf_definition ON %1$I.workflow_definition FOR ALL TO company_rag_app USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())', schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.workflow_definition TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.workflow_definition_id_seq TO company_rag_app', schema_record.schema_name);
    END LOOP;
END $$;
