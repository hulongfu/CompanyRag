-- ================================================
-- 文档发布审批（可读性 + 并发去重）- 数据库迁移 V6
-- 目的：
--   1. 为每个租户 schema 兜底创建 workflow_instance / workflow_approval_task 两表
--   2. 为 workflow_approval_task 增加 decision_reason / document_id 两列
--   3. 建「同一文档只允许一张待审批单」的部分唯一索引
--   4. 免审模式历史数据回填：status=2 且 publish_status=NONE → PUBLISHED
-- 日期：2026-10-20
-- ================================================
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径是应用启动 runner SchemaMigrationConfig.migrateWorkflowTables
--   与 migratePublishStatusBackfill。
--   但 production 以非属主 company_rag_app 启动时，DDL 会因 must be owner 被降级为 warn，
--   结构不会落地 —— 因此【生产环境必须由 DBA 以 superuser 手动执行本文件】，
--   否则审批入口会报 relation does not exist（该依赖已写入 deploy-log.md 部署清单）。
--
-- 结构单一来源：company-rag-common 模块 constant.WorkflowDdl（本文件与它逐字段一致）。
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
        -- 1. 工作流实例表
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.workflow_instance (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                graph_id VARCHAR(128) NOT NULL,
                status VARCHAR(32) NOT NULL,
                current_node VARCHAR(128),
                interrupted_at VARCHAR(128),
                thread_id VARCHAR(256) NOT NULL,
                created_by VARCHAR(64),
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            )
        ', schema_record.schema_name);
        EXECUTE format(
            'CREATE INDEX IF NOT EXISTS idx_%1$s_wf_inst_status ON %1$I.workflow_instance (tenant_id, status)',
            schema_record.schema_name);

        -- 2. 审批任务表（含 decision_reason / document_id 两列）
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.workflow_approval_task (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                instance_id BIGINT NOT NULL,
                node_id VARCHAR(128) NOT NULL,
                approver_role VARCHAR(64) NOT NULL,
                status VARCHAR(32) NOT NULL,
                payload_json TEXT,
                decision_reason VARCHAR(512) NULL,
                document_id BIGINT NULL,
                decided_at TIMESTAMP,
                created_at TIMESTAMP DEFAULT now()
            )
        ', schema_record.schema_name);
        EXECUTE format(
            'CREATE INDEX IF NOT EXISTS idx_%1$s_wf_task_tenant_status ON %1$I.workflow_approval_task (tenant_id, status)',
            schema_record.schema_name);
        EXECUTE format(
            'CREATE INDEX IF NOT EXISTS idx_%1$s_wf_task_instance ON %1$I.workflow_approval_task (instance_id)',
            schema_record.schema_name);

        -- 存量表补列（IF NOT EXISTS 幂等）
        EXECUTE format(
            'ALTER TABLE %1$I.workflow_approval_task ADD COLUMN IF NOT EXISTS decision_reason VARCHAR(512) NULL',
            schema_record.schema_name);
        EXECUTE format(
            'ALTER TABLE %1$I.workflow_approval_task ADD COLUMN IF NOT EXISTS document_id BIGINT NULL',
            schema_record.schema_name);

        -- 3. 并发去重的唯一可靠防线：同一文档只允许一张待审批单。
        --    全仓无 RLock，「查后插」必然有竞态，只能靠 DB 唯一约束兜住。
        EXECUTE format(
            'CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_task_pending_doc '
            || 'ON %1$I.workflow_approval_task (document_id) '
            || 'WHERE status = ''PENDING'' AND document_id IS NOT NULL',
            schema_record.schema_name);

        -- 4. RLS：与既有业务表同构，policy 基于 current_tenant_id()
        EXECUTE format('ALTER TABLE %1$I.workflow_instance ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_instance FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_wf_instance ON %1$I.workflow_instance',
            schema_record.schema_name);
        EXECUTE format(
            'CREATE POLICY tenant_isolation_wf_instance ON %1$I.workflow_instance '
            || 'FOR ALL TO company_rag_app '
            || 'USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())',
            schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_wf_task ON %1$I.workflow_approval_task',
            schema_record.schema_name);
        EXECUTE format(
            'CREATE POLICY tenant_isolation_wf_task ON %1$I.workflow_approval_task '
            || 'FOR ALL TO company_rag_app '
            || 'USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())',
            schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.workflow_instance TO company_rag_app',
            schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.workflow_approval_task TO company_rag_app',
            schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.workflow_instance_id_seq TO company_rag_app',
            schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.workflow_approval_task_id_seq TO company_rag_app',
            schema_record.schema_name);

        -- 6. checkpoint 表（graph-core PostgresSaver 内置结构）。
        --    ⚠ 表名必须【不加引号】书写：框架 DDL 用的是裸 GraphThread，PG 会折叠成小写 graphthread；
        --      若这里用 %I 生成带引号的 "GraphThread"，saver 之后按裸名（折叠小写）将找不到表。
        --      因此 schema 用 %1$I 转义、表名裸写。
        --    必须由 superuser 预建：应用身份对租户 schema 只有 USAGE 无 CREATE，saver 自建必然 42501。
        --    无 tenant_id 列 → 不加 RLS（加了反而完全读不到），隔离完全依赖 schema。
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$s.GraphThread (
                thread_id UUID PRIMARY KEY,
                thread_name VARCHAR(255),
                is_released BOOLEAN DEFAULT FALSE NOT NULL
            )
        ', schema_record.schema_name);
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$s.GraphCheckpoint (
                checkpoint_id UUID PRIMARY KEY,
                parent_checkpoint_id UUID,
                thread_id UUID NOT NULL,
                node_id VARCHAR(255),
                next_node_id VARCHAR(255),
                state_data JSONB NOT NULL,
                state_content_type VARCHAR(100) NOT NULL,
                saved_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
                CONSTRAINT fk_thread FOREIGN KEY (thread_id)
                    REFERENCES %1$s.GraphThread (thread_id) ON DELETE CASCADE
            )
        ', schema_record.schema_name);
        EXECUTE format(
            'CREATE INDEX IF NOT EXISTS idx_%1$s_lg4jcheckpoint_thread_id ON %1$s.GraphCheckpoint (thread_id)',
            schema_record.schema_name);
        EXECUTE format(
            'CREATE INDEX IF NOT EXISTS idx_%1$s_lg4jcheckpoint_thread_id_saved_at_desc '
            || 'ON %1$s.GraphCheckpoint (thread_id, saved_at DESC)',
            schema_record.schema_name);
        EXECUTE format(
            'CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_unique_lg4jthread_thread_name_unreleased '
            || 'ON %1$s.GraphThread (thread_name) WHERE is_released = FALSE',
            schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.GraphThread TO company_rag_app',
            schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.GraphCheckpoint TO company_rag_app',
            schema_record.schema_name);

        -- 5. 免审模式历史数据一次性回填：已向量化但发布态停留在 NONE → 收敛为 PUBLISHED。
        --    不回填会让存量已入库文档在新发布态判定下变成「未发布」，检索可见性倒退。
        EXECUTE format(
            'UPDATE %I.rag_document SET publish_status = %L WHERE status = 2 AND publish_status = %L',
            schema_record.schema_name, 'PUBLISHED', 'NONE');
    END LOOP;
END $$;

-- ================================================
-- 验证脚本（手动执行）
-- ================================================
-- 1. 确认每个租户 schema 都有 workflow 两表
--    SELECT table_schema, table_name FROM information_schema.tables
--    WHERE table_name IN ('workflow_instance', 'workflow_approval_task') ORDER BY 1, 2;
--
-- 2. 确认两列已补齐
--    SELECT table_schema, column_name FROM information_schema.columns
--    WHERE table_name = 'workflow_approval_task'
--      AND column_name IN ('decision_reason', 'document_id') ORDER BY 1, 2;
--
-- 3. 确认部分唯一索引存在
--    SELECT indexname FROM pg_indexes WHERE indexname LIKE '%wf_task_pending_doc' ORDER BY 1;
--
-- 4. 确认回填后不存在「已向量化但仍 NONE」的行
--    SELECT count(*) FROM tenant_xxx.rag_document WHERE status = 2 AND publish_status = 'NONE';
