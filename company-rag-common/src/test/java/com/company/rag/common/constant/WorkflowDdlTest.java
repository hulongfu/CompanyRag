package com.company.rag.common.constant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * {@link WorkflowDdl} 单元测试。
 *
 * <p>该模板是三处结构的单一来源（新建租户 TenantServiceImpl、存量租户启动 runner、
 * V6 手动迁移），一旦占位符展开出错，会让存量租户与新租户结构静默漂移，故重点验证
 * 「schema 渲染到每一个限定名」与「无残留占位符」。</p>
 */
class WorkflowDdlTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("%(?:\\d+\\$)?s");

    @Test
    void build_containsBothTablesAndKeyParts() {
        String ddl = WorkflowDdl.build("tenant_a");

        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.workflow_instance"));
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.workflow_approval_task"));
        assertTrue(ddl.contains("idx_tenant_a_wf_inst_status"));
        assertTrue(ddl.contains("idx_tenant_a_wf_task_tenant_status"));
        assertTrue(ddl.contains("idx_tenant_a_wf_task_instance"));
        assertTrue(ddl.contains("ENABLE ROW LEVEL SECURITY"));
        assertTrue(ddl.contains("FORCE ROW LEVEL SECURITY"));
        assertTrue(ddl.contains("tenant_isolation_wf_instance"));
        assertTrue(ddl.contains("tenant_isolation_wf_task"));
        assertTrue(ddl.contains("current_tenant_id()"));
        assertTrue(ddl.contains("GRANT USAGE, SELECT ON SEQUENCE tenant_a.workflow_instance_id_seq"));
        assertTrue(ddl.contains("GRANT USAGE, SELECT ON SEQUENCE tenant_a.workflow_approval_task_id_seq"));
    }

    @Test
    void build_containsApprovalReadabilityColumnsAndPartialUniqueIndex() {
        String ddl = WorkflowDdl.build("tenant_a");

        // 审批可读性两列（decision_reason 供列表页直接展示理由，document_id 供去重与反查）
        assertTrue(ddl.contains("decision_reason VARCHAR(512) NULL"));
        assertTrue(ddl.contains("document_id BIGINT NULL"));
        // 并发去重唯一防线：部分唯一索引必须带 WHERE 条件，否则会禁掉同一文档的历史审批记录
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_a_wf_task_pending_doc "
                + "ON tenant_a.workflow_approval_task (document_id)"));
        assertTrue(ddl.contains("WHERE status = 'PENDING' AND document_id IS NOT NULL"));
    }

    @Test
    void build_containsCheckpointTablesMatchingFrameworkSaverSchema() {
        String ddl = WorkflowDdl.build("tenant_a");

        // checkpoint 表由 graph-core 的 PostgresSaver 读写：表名/列名必须与其内置 DDL 一致，
        // 且必须用裸名（不加引号）—— PG 折叠为小写，加引号会让 saver 按裸名查不到表。
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.GraphThread"));
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.GraphCheckpoint"));
        assertTrue(ddl.contains("thread_id UUID PRIMARY KEY"));
        assertTrue(ddl.contains("is_released BOOLEAN DEFAULT FALSE NOT NULL"));
        assertTrue(ddl.contains("state_data JSONB NOT NULL"));
        assertTrue(ddl.contains("state_content_type VARCHAR(100) NOT NULL"));
        assertTrue(ddl.contains("REFERENCES tenant_a.GraphThread (thread_id) ON DELETE CASCADE"));
        assertTrue(ddl.contains("idx_tenant_a_lg4jcheckpoint_thread_id_saved_at_desc"));
        assertTrue(ddl.contains("idx_tenant_a_unique_lg4jthread_thread_name_unreleased"));
        // 应用身份必须拿到 DML 权限，否则 saver 读写 checkpoint 直接 42501
        assertTrue(ddl.contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a.GraphThread"));
        assertTrue(ddl.contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a.GraphCheckpoint"));
        // 无 tenant_id 列 → 严禁套 RLS，否则策略条件引用不存在的列会让该租户完全读不到
        assertEquals(3, ddl.split("ENABLE ROW LEVEL SECURITY", -1).length - 1,
                "RLS 只能套在三张带 tenant_id 的 workflow 表上，checkpoint 表加了会完全读不到");
    }

    /** 框架 PostgresSaver 内置 DDL 里的索引名（无前缀），项目侧绝不能出现，否则同表叠出两套索引 */
    private static final java.util.List<String> FRAMEWORK_UNPREFIXED_INDEXES = java.util.List.of(
            "idx_lg4jcheckpoint_thread_id",
            "idx_lg4jcheckpoint_thread_id_saved_at_desc",
            "idx_unique_lg4jthread_thread_name_unreleased");

    @Test
    void buildCheckpoint_usesPrefixedAndIdempotentIndexNames() {
        String ddl = WorkflowDdl.buildCheckpoint("tenant_a");

        // 索引名必须带 schema 前缀：索引名 schema 内唯一，无前缀名与框架那份互不冲突 → 双份索引
        assertTrue(ddl.contains("CREATE INDEX IF NOT EXISTS idx_tenant_a_lg4jcheckpoint_thread_id"));
        assertTrue(ddl.contains("ON tenant_a.GraphCheckpoint (thread_id)"));
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS "
                + "idx_tenant_a_unique_lg4jthread_thread_name_unreleased"));
        // 重启/多实例重放的前提：任何 CREATE 都必须带 IF NOT EXISTS，否则第二次必抛 already exists
        assertTrue(ddl.contains("CREATE INDEX IF NOT EXISTS"));
        assertFalse(ddl.contains("CREATE INDEX idx_"), "存在无 IF NOT EXISTS 的 CREATE INDEX");
        assertFalse(ddl.contains("CREATE UNIQUE INDEX idx_"), "存在无 IF NOT EXISTS 的 CREATE UNIQUE INDEX");
        for (String frameworkIndex : FRAMEWORK_UNPREFIXED_INDEXES) {
            assertFalse(ddl.contains(" " + frameworkIndex),
                    "出现了框架的无前缀索引名，会与项目前缀索引叠成两套：" + frameworkIndex);
        }
    }

    @Test
    void buildCheckpoint_omitsGrantAndRlsSoApplicationIdentityCanExecuteIt() {
        String ddl = WorkflowDdl.buildCheckpoint("tenant_a");

        // saver 以应用身份执行：GRANT 非自己属主的表会 42501 并把整批（含建表）一起回滚，
        // RLS/policy 需要属主权限且 checkpoint 表无 tenant_id 列，套上会完全读不到。
        assertFalse(ddl.contains("GRANT"), "saver 通道不能带 GRANT：非属主执行必 42501 拖垮整批 DDL");
        assertFalse(ddl.contains("ROW LEVEL SECURITY"));
        assertFalse(ddl.contains("POLICY"));
        // 但两张表本身必须在，否则 saver 读写直接 relation does not exist
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.GraphThread"));
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.GraphCheckpoint"));
    }

    @Test
    void buildCheckpoint_isContainedInBuildSoBothChannelsShareOneSchema() {
        // 预建通道（superuser）与 saver 自建通道必须逐字同源，否则两条通道各建一套结构又回到双索引
        String schema = "tenant_share";
        assertTrue(WorkflowDdl.build(schema).contains(WorkflowDdl.buildCheckpoint(schema)),
                "build() 与 buildCheckpoint() 已漂移：checkpoint 结构出现两份真相");
    }

    @Test
    void buildCheckpointDrop_dropsBothTablesScopedToSchema() {
        String drop = WorkflowDdl.buildCheckpointDrop("tenant_a");
        assertTrue(drop.contains("DROP TABLE IF EXISTS tenant_a.GraphCheckpoint CASCADE"));
        assertTrue(drop.contains("DROP TABLE IF EXISTS tenant_a.GraphThread CASCADE"));
        assertFalse(drop.contains("DROP TABLE IF EXISTS GraphCheckpoint"),
                "不限定 schema 的 DROP 会随 search_path 漂移到别的租户");
    }

    @Test
    void build_leavesNoUnrenderedPlaceholder() {
        String ddl = WorkflowDdl.build("tenant_abc_123");
        Matcher matcher = PLACEHOLDER.matcher(ddl);
        assertFalse(matcher.find(), "模板存在未渲染的占位符：索引式 %1$s 被误改为普通 %s 时只会填第一个");
    }

    @Test
    void build_rendersSchemaIntoEverySchemaQualifiedName() {
        String schema = "tenant_7";
        String ddl = WorkflowDdl.build(schema);
        // 每张表/索引/策略/grant 都必须落在指定 schema 下，漏一处会建到 public 造成跨租户可见
        int occurrences = ddl.split(schema, -1).length - 1;
        assertTrue(occurrences >= 20, "schema 名出现次数异常，疑似有未限定 schema 的对象：" + occurrences);
        assertFalse(ddl.contains(" public.workflow"));
    }

    @Test
    void build_isIdempotentReplaySafe() {
        // 启动 runner 每次启动都会重放，模板内不得出现无 IF NOT EXISTS 的 CREATE / 裸 DROP
        String ddl = WorkflowDdl.build("tenant_a");
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS"));
        assertTrue(ddl.contains("CREATE INDEX IF NOT EXISTS"));
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS"));
        assertTrue(ddl.contains("DROP POLICY IF EXISTS"));
        // workflow 三表 + checkpoint 两表
        assertEquals(5, ddl.split("CREATE TABLE IF NOT EXISTS", -1).length - 1);
    }

    @Test
    void build_doesNotValidateSchemaName() {
        // 校验责任归属明确：本类只做渲染，schema 名白名单校验在 TenantServiceImpl.buildWorkflowTableSql
        // 与 SchemaMigrationConfig.forAllTenantSchemas 各自完成，故这里固化「不校验」的行为
        assertTrue(WorkflowDdl.build("bad; DROP TABLE x").contains("bad; DROP TABLE x.workflow_instance"));
    }

    /** 从 TEMPLATE 渲染结果提取「列名 + 类型 token」清单（以 TEMPLATE 为基准做包含式比对） */
    private static final java.util.List<String> DEFINITION_COLUMNS = java.util.List.of(
            "graph_id VARCHAR(128) NOT NULL",
            "name VARCHAR(255) NOT NULL",
            "description VARCHAR(1000)",
            "input_schema TEXT",
            "spec_json TEXT NOT NULL",
            "status VARCHAR(32) NOT NULL");
    private static final java.util.List<String> INSTANCE_ORIGIN_COLUMNS = java.util.List.of(
            "origin_session_id VARCHAR(128)",
            "origin_user_id BIGINT");

    private static String readClasspath(String path) throws Exception {
        try (var in = new org.springframework.core.io.ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    void build_containsWorkflowDefinitionTableWithRlsAndOriginColumns() {
        String ddl = WorkflowDdl.build("tenant_a");
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.workflow_definition"));
        for (String col : DEFINITION_COLUMNS) {
            assertTrue(ddl.contains(col), "workflow_definition 缺列定义：" + col);
        }
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_a_wf_def_graph_id ON tenant_a.workflow_definition (graph_id)"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_definition ENABLE ROW LEVEL SECURITY"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_definition FORCE ROW LEVEL SECURITY"));
        assertTrue(ddl.contains("CREATE POLICY tenant_isolation_wf_definition ON tenant_a.workflow_definition"));
        assertTrue(ddl.contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a.workflow_definition TO company_rag_app"));
        assertTrue(ddl.contains("GRANT USAGE, SELECT ON SEQUENCE tenant_a.workflow_definition_id_seq TO company_rag_app"));
        // 存量租户补列：workflow_instance 建表语句对存量租户是 no-op，两列必须 ADD COLUMN IF NOT EXISTS 单独补
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128)"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT"));
    }

    @Test
    void initSqlAndV7MigrationContainEveryTemplateColumn() throws Exception {
        // S1 机器守卫：TEMPLATE 有、init.sql 或 V7 缺 = 实现期最常见的漏抄方向（读不到文件即失败）
        String initSql = readClasspath("init.sql");
        String v7 = readClasspath("migrations/V7__workflow_definition.sql");
        for (String col : DEFINITION_COLUMNS) {
            assertTrue(initSql.contains(col), "TEMPLATE 有、sql/init.sql 缺 workflow_definition 列：" + col);
            assertTrue(v7.contains(col), "TEMPLATE 有、sql/migrations/V7__workflow_definition.sql 缺列：" + col);
        }
        for (String col : INSTANCE_ORIGIN_COLUMNS) {
            assertTrue(initSql.contains("ADD COLUMN IF NOT EXISTS " + col), "init.sql 缺 workflow_instance 补列：" + col);
            assertTrue(v7.contains("ADD COLUMN IF NOT EXISTS " + col), "V7 缺 workflow_instance 补列：" + col);
        }
        // 无残留占位符守卫：V7 是「未渲染模板原文」，合法含 %1$I / %1$s（format 位置参数），
        // 不能用 WorkflowDdlTest.PLACEHOLDER（%(?:\d+\$)?s 会连 %1$s 一起命中，恒红）。
        // 只想拦「漏写位置参数的裸 %s」——而 "%1$s".contains("%s")==false，故字面量子串判定即可。
        assertFalse(v7.contains("%s"), "V7 存在未带位置参数的裸 %s 占位符");
    }

    /** spec §3.3 断言①：锁死「新建租户 CREATE 路径」含新列/新约束、且不再带 approver_role NOT NULL。 */
    @Test
    void build_approvalTaskTargetColumnsMatchSharedConstantsAndDropNotNull() {
        String ddl = WorkflowDdl.build("tenant_a");
        assertTrue(ddl.contains(WorkflowDdl.APPROVER_GROUP_ID_COLUMN),
                "workflow_approval_task 缺分组列（路径 A 回退）：" + WorkflowDdl.APPROVER_GROUP_ID_COLUMN);
        assertFalse(ddl.contains("approver_role VARCHAR(64) NOT NULL"),
                "approver_role 仍是 NOT NULL：只配 group 的节点无法建单");
        // 约束名与 CHECK 表达式必须来自共享常量：名字不一致会让 V12 的 DROP CONSTRAINT 打空、
        // 同一张表叠出两条 CHECK，此后改名/删除只命中其一
        assertTrue(ddl.contains("CONSTRAINT " + WorkflowDdl.APPROVER_TARGET_CONSTRAINT
                + " CHECK (" + WorkflowDdl.APPROVER_TARGET_CHECK + ")"),
                "CREATE TABLE 段的 CHECK 未引用共享常量，与 V12 存在漂移风险");
        // 存量租户走 ALTER 路径：CREATE TABLE 对已建表是 no-op，两列/约束必须各自补一段
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task ADD COLUMN IF NOT EXISTS "
                + WorkflowDdl.APPROVER_GROUP_ID_COLUMN));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task "
                + "ALTER COLUMN approver_role DROP NOT NULL"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task "
                + "DROP CONSTRAINT IF EXISTS " + WorkflowDdl.APPROVER_TARGET_CONSTRAINT));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task ADD CONSTRAINT "
                + WorkflowDdl.APPROVER_TARGET_CONSTRAINT + " CHECK ("
                + WorkflowDdl.APPROVER_TARGET_CHECK + ")"));
    }

    /** V12 与 init.sql 的结构存档必须与共享常量逐字一致（spec §3.2：禁止另写一份字面量）。 */
    @Test
    void v12MigrationAndInitSqlReuseTheSharedColumnAndConstraintLiterals() throws Exception {
        String v12 = readClasspath("migrations/V12__approval_task_group.sql");
        String initSql = readClasspath("init.sql");
        for (String literal : java.util.List.of(WorkflowDdl.APPROVER_GROUP_ID_COLUMN,
                WorkflowDdl.APPROVER_TARGET_CONSTRAINT, WorkflowDdl.APPROVER_TARGET_CHECK)) {
            assertTrue(v12.contains(literal), "V12 缺共享字面量：" + literal);
            assertTrue(initSql.contains(literal), "sql/init.sql 缺共享字面量：" + literal);
        }
        assertTrue(v12.contains("ALTER COLUMN approver_role DROP NOT NULL"));
        assertTrue(v12.contains("DROP CONSTRAINT IF EXISTS " + WorkflowDdl.APPROVER_TARGET_CONSTRAINT),
                "V12 缺 DROP CONSTRAINT：ADD CONSTRAINT 无 IF NOT EXISTS，重放必失败");
        assertFalse(v12.contains("approver_role VARCHAR(64) NOT NULL"), "V12 不应再声明 NOT NULL");
        assertFalse(v12.contains("%s"), "V12 存在未带位置参数的裸 %s 占位符");
    }
}
