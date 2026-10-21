package com.company.rag.common.constant;

/**
 * 通用审批工作流两张表的 DDL 单一来源。
 *
 * <p>存在理由：workflow 两表此前只在新建租户时创建（{@code TenantServiceImpl.createTenantSchema}），
 * 存量租户与启动兜底 runner 需要同一份结构。两处各写一份必然漂移（列名/类型/索引不一致），
 * 故与 {@link EvalRegressionReportDdl} 同款做法：模板放 common，调用方只渲染 schema。</p>
 *
 * <p>模板内占位全部为索引式 {@code %1$s} 且都等于同一 schemaName，
 * 切勿改成普通 {@code %s} 多参展开（只会填第一个，其余残留导致
 * MissingFormatArgumentException）。</p>
 *
 * <p>RLS 与既有业务表同构，policy 基于 {@code current_tenant_id()}。</p>
 */
public final class WorkflowDdl {

    private WorkflowDdl() {
        // 工具类，禁止实例化
    }

    private static final String TEMPLATE = """
            CREATE TABLE IF NOT EXISTS %1$s.workflow_instance (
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
            );
            CREATE INDEX IF NOT EXISTS idx_%1$s_wf_inst_status ON %1$s.workflow_instance (tenant_id, status);

            CREATE TABLE IF NOT EXISTS %1$s.workflow_approval_task (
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
            );
            CREATE INDEX IF NOT EXISTS idx_%1$s_wf_task_tenant_status ON %1$s.workflow_approval_task (tenant_id, status);
            CREATE INDEX IF NOT EXISTS idx_%1$s_wf_task_instance ON %1$s.workflow_approval_task (instance_id);
            -- 并发去重的唯一可靠防线：同一文档只允许一张待审批单。
            -- 全仓无 RLock，「查后插」必然有竞态，只能靠 DB 唯一约束兜住。
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_task_pending_doc ON %1$s.workflow_approval_task (document_id)
                WHERE status = 'PENDING' AND document_id IS NOT NULL;

            ALTER TABLE %1$s.workflow_instance ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.workflow_instance FORCE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.workflow_approval_task ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.workflow_approval_task FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_wf_instance ON %1$s.workflow_instance;
            CREATE POLICY tenant_isolation_wf_instance ON %1$s.workflow_instance
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            DROP POLICY IF EXISTS tenant_isolation_wf_task ON %1$s.workflow_approval_task;
            CREATE POLICY tenant_isolation_wf_task ON %1$s.workflow_approval_task
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.workflow_instance TO company_rag_app;
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.workflow_approval_task TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.workflow_instance_id_seq TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.workflow_approval_task_id_seq TO company_rag_app;
            """;

    /** 渲染指定 schema 的 workflow 两表 DDL（建表 + 索引 + RLS + policy）。 */
    public static String build(String schemaName) {
        return String.format(TEMPLATE, schemaName);
    }
}
