package com.company.rag.common.constant;

/**
 * 通用审批工作流三张表的 DDL 单一来源。
 *
 * <p>存在理由：workflow 三表此前只在新建租户时创建（{@code TenantServiceImpl.createTenantSchema}），
 * 存量租户与启动兜底 runner 需要同一份结构。两处各写一份必然漂移（列名/类型/索引不一致），
 * 故与 {@link EvalRegressionReportDdl} 同款做法：模板放 common，调用方只渲染 schema。</p>
 *
 * <p>三张表为 {@code workflow_instance} / {@code workflow_approval_task} /
 * {@code workflow_definition}（Agent 可选工作流的租户自建流程定义）。</p>
 *
 * <p>模板内占位全部为索引式 {@code %1$s} 且都等于同一 schemaName，
 * 切勿改成普通 {@code %s} 多参展开（只会填第一个，其余残留导致
 * MissingFormatArgumentException）。</p>
 *
 * <p>RLS 与既有业务表同构，policy 基于 {@code current_tenant_id()}。</p>
 *
 * <p>审批目标（approver_role / approver_group_id）的列定义与 CHECK 以三个 public 常量为唯一来源，
 * 新建租户 CREATE 段、存量租户 ALTER 段与 {@code sql/migrations/V12__approval_task_group.sql}
 * 三处共用。</p>
 */
public final class WorkflowDdl {

    private WorkflowDdl() {
        // 工具类，禁止实例化
    }

    /**
     * 审批目标分组列（spec §3.2）。与 V12 的 {@code ADD COLUMN} 共用同一份字面量。
     *
     * <p>声明位置必须在 {@link #TEMPLATE} 之前：TEMPLATE 以字符串拼接引用这三个常量，
     * 放在其后会触发 illegal forward reference 编译错误。</p>
     */
    public static final String APPROVER_GROUP_ID_COLUMN = "approver_group_id BIGINT NULL";

    /** 审批目标约束名。名字不一致会让 V12 的 DROP CONSTRAINT 打空、同一张表叠出两条 CHECK。 */
    public static final String APPROVER_TARGET_CONSTRAINT = "chk_wf_appr_target";

    /** 审批目标 CHECK：二者恰居其一。approver_role 可空后，这是 fail-open 的唯一 DB 层防线（P2）。 */
    public static final String APPROVER_TARGET_CHECK =
            "((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1)";

    /**
     * checkpoint 两表及其索引的结构（框架 saver 读写的裸表名 + 项目自有前缀索引名）。
     *
     * <p>单独成常量有两个理由：① saver 侧只需这一段，跑整个 {@link #TEMPLATE} 会连带
     * RLS/policy/grant，应用身份必然 42501；② saver 必须与预建通道用同一份索引名，否则
     * 各建一套就是双份索引写放大（runbook 6.1 第 12 条）。</p>
     *
     * <p>索引名必须带 schema 前缀：索引名是 schema 级唯一的，框架 saver 用的是无前缀名，
     * 与本项目前缀名互不冲突，于是同一张表上会堆出两套索引。</p>
     */
    private static final String CHECKPOINT_TEMPLATE = """
            -- checkpoint 表：结构必须与 graph-core 的 PostgresSaver 内置 DDL 逐字段一致
            -- （表名/列名不可改，saver 按未限定名读写，落点由 search_path 决定）。
            -- 必须在此预建：应用身份对租户 schema 只有 USAGE 无 CREATE，saver 自建必然 42501。
            -- 无 tenant_id 列，隔离完全依赖 schema（对齐 workflow-infra 设计 §5.2）。
            CREATE TABLE IF NOT EXISTS %1$s.GraphThread (
                thread_id UUID PRIMARY KEY,
                thread_name VARCHAR(255),
                is_released BOOLEAN DEFAULT FALSE NOT NULL
            );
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
            );
            CREATE INDEX IF NOT EXISTS idx_%1$s_lg4jcheckpoint_thread_id
                ON %1$s.GraphCheckpoint (thread_id);
            CREATE INDEX IF NOT EXISTS idx_%1$s_lg4jcheckpoint_thread_id_saved_at_desc
                ON %1$s.GraphCheckpoint (thread_id, saved_at DESC);
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_unique_lg4jthread_thread_name_unreleased
                ON %1$s.GraphThread (thread_name) WHERE is_released = FALSE;
            """;

    /** checkpoint 两表的删除语句（限定 schema，避免误删其他租户；CASCADE 连带索引/外键）。 */
    private static final String CHECKPOINT_DROP_TEMPLATE = """
            DROP TABLE IF EXISTS %1$s.GraphCheckpoint CASCADE;
            DROP TABLE IF EXISTS %1$s.GraphThread CASCADE;
            """;

    /**
     * checkpoint 两表的授权（仅 superuser 预建通道用）。
     *
     * <p>不放进 {@link #CHECKPOINT_TEMPLATE}：saver 以应用身份执行，若表属主不是它，
     * {@code GRANT} 会抛 42501 并把整批（含建表）一起回滚，反而让「应用自建」这条通道失效。
     * 应用自己建的表本就是它所有，本来也不需要 GRANT。</p>
     */
    private static final String CHECKPOINT_GRANT_TEMPLATE = """
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.GraphThread TO company_rag_app;
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.GraphCheckpoint TO company_rag_app;
            """;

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
                approver_role VARCHAR(64) NULL,
                %2$s,
                status VARCHAR(32) NOT NULL,
                payload_json TEXT,
                decision_reason VARCHAR(512) NULL,
                document_id BIGINT NULL,
                decided_at TIMESTAMP,
                created_at TIMESTAMP DEFAULT now(),
                CONSTRAINT %3$s CHECK (%4$s)
            );
            CREATE INDEX IF NOT EXISTS idx_%1$s_wf_task_tenant_status ON %1$s.workflow_approval_task (tenant_id, status);
            CREATE INDEX IF NOT EXISTS idx_%1$s_wf_task_instance ON %1$s.workflow_approval_task (instance_id);
            -- 并发去重的唯一可靠防线：同一文档只允许一张待审批单。
            -- 全仓无 RLock，「查后插」必然有竞态，只能靠 DB 唯一约束兜住。
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_task_pending_doc ON %1$s.workflow_approval_task (document_id)
                WHERE status = 'PENDING' AND document_id IS NOT NULL;

            CREATE TABLE IF NOT EXISTS %1$s.workflow_definition (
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
            );
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_def_graph_id ON %1$s.workflow_definition (graph_id);

            -- 发起人回传定位列（Agent 发起时落库；非 Agent 发起为 NULL）
            ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128);
            ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT;

            -- 客户端幂等键：重复 start 不得重复建实例（runbook 6.1 第 11 条）。
            -- 用部分唯一索引而非全列唯一：未携带幂等键的启动为 NULL，Postgres 默认不约束 NULL，
            -- 这类启动保持「每次一条新实例」的原语义。
            ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128);
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_inst_idempotency
                ON %1$s.workflow_instance (idempotency_key) WHERE idempotency_key IS NOT NULL;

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

            ALTER TABLE %1$s.workflow_definition ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.workflow_definition FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_wf_definition ON %1$s.workflow_definition;
            CREATE POLICY tenant_isolation_wf_definition ON %1$s.workflow_definition
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.workflow_definition TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.workflow_definition_id_seq TO company_rag_app;

            -- 审批目标列与约束（spec §3.2 路径 B）：上面的 CREATE TABLE 对存量租户是 no-op，
            -- 新列与 CHECK 必须各自补一段，否则老 schema 建 group 单直接撞 42703。
            -- ADD CONSTRAINT 无 IF NOT EXISTS，靠前置 DROP 保证启动 runner 每次重放幂等
            -- （对齐本文件 DROP POLICY IF EXISTS 的处理）。
            ALTER TABLE %1$s.workflow_approval_task ADD COLUMN IF NOT EXISTS %2$s;
            ALTER TABLE %1$s.workflow_approval_task ALTER COLUMN approver_role DROP NOT NULL;
            ALTER TABLE %1$s.workflow_approval_task DROP CONSTRAINT IF EXISTS %3$s;
            ALTER TABLE %1$s.workflow_approval_task ADD CONSTRAINT %3$s CHECK (%4$s);

             """ + CHECKPOINT_TEMPLATE + CHECKPOINT_GRANT_TEMPLATE;

    /** 渲染指定 schema 的 workflow 三表 DDL（建表 + 索引 + 补列 + RLS + policy + checkpoint 表）。 */
    public static String build(String schemaName) {
        return String.format(TEMPLATE, schemaName, APPROVER_GROUP_ID_COLUMN,
                APPROVER_TARGET_CONSTRAINT, APPROVER_TARGET_CHECK);
    }

    /**
     * 只渲染 checkpoint 两表及其索引（saver 自建通道用，见 saver 侧 {@code ensureTablesForCurrentTenant}）。
     *
     * <p>不含 RLS/policy/grant 之外的任何 workflow 表内容：saver 每次首建都在请求线程上跑，
     * 让它执行整份 {@link #build} 会连带 {@code DROP POLICY}/{@code CREATE POLICY}，
     * 应用身份必然 42501 而把整段 DDL 一起失败掉。</p>
     */
    public static String buildCheckpoint(String schemaName) {
        return String.format(CHECKPOINT_TEMPLATE, schemaName);
    }

    /**
     * 删除 checkpoint 两表（仅测试重建用）。
     *
     * <p>表名必须裸写：saver 按未限定名读写，DROP 也要落在 {@code search_path} 指向的同一张表上，
     * 但索引/约束会随 {@code CASCADE} 一并删除，故这里限定 schema 以免误删别的租户。</p>
     */
    public static String buildCheckpointDrop(String schemaName) {
        return String.format(CHECKPOINT_DROP_TEMPLATE, schemaName);
    }
}
