package com.company.rag.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.company.rag.common.constant.ApproverGroupDdl;
import com.company.rag.common.constant.EvalRegressionReportDdl;
import com.company.rag.common.constant.WorkflowDdl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 9 个零覆盖启动迁移 runner 的行为快照测试（#1/#2/#3/#5/#6/#7/#8/#9/#10）。
 *
 * <p><b>钉死现状、非认可现状</b>：本类的断言记录的是改造前的真实行为，其中 {@code #3}/{@code #5}
 * 的「整轮 try」——一个租户 DDL 失败会让其余全部租户静默不迁移、启动照常成功——是已知缺陷
 * （spec §8-X1），本轮不修，只用断言把它锚死，使后续任何"顺手改成 per-schema"都必须先面对
 * 一次显式决策。同理 {@code #9} 的「非权限类异常仍打 warn」也是现状而非理想级别。</p>
 *
 * <p>每个 runner 固定 3 条用例（正常 / 边界 / 异常），共 27 条。日志断言用内存
 * {@link ListAppender} 而非 {@code Level.OFF}：静音不能丢事件，否则「恰好 1 条失败日志」
 * 「非法名被跳过」这类断言拿不到事件而假红。appender 必须同时挂到 {@code SchemaMigrationConfig}
 * 与 {@code TenantSchemaMigration} 两个 logger——后者是收敛后骨架打印非法名 warn 的位置，
 * 只挂前者会让"骨架跳过非法名"的断言取不到事件。</p>
 */
class SchemaMigrationRunnerCoverageTest {

    /** 骨架 logger 名：收敛前该类尚不存在，按名字取 logger 可为收敛后的断言预留挂载点。 */
    private static final String SKELETON_LOGGER = "com.company.rag.bootstrap.TenantSchemaMigration";

    private JdbcTemplate jdbcTemplate;
    private SchemaMigrationConfig config;

    private ListAppender<ILoggingEvent> configAppender;
    private ListAppender<ILoggingEvent> skeletonAppender;

    /** 还原用：测试前两个 logger 的原始 Level 与可加性。 */
    private Level originalConfigLevel;
    private Level originalSkeletonLevel;
    private boolean originalConfigAdditive;
    private boolean originalSkeletonAdditive;

    @BeforeEach
    void setUp() {
        Logger configLogger = attachAppender(SchemaMigrationConfig.class.getName(), true);
        Logger skeletonLogger = attachAppender(SKELETON_LOGGER, false);
        originalConfigLevel = configLogger.getLevel();
        originalConfigAdditive = configLogger.isAdditive();
        originalSkeletonLevel = skeletonLogger.getLevel();
        originalSkeletonAdditive = skeletonLogger.isAdditive();

        jdbcTemplate = mock(JdbcTemplate.class);
        config = new SchemaMigrationConfig(jdbcTemplate);
    }

    @AfterEach
    void tearDown() {
        detachAppender(SchemaMigrationConfig.class.getName(), configAppender,
                originalConfigLevel, originalConfigAdditive);
        detachAppender(SKELETON_LOGGER, skeletonAppender,
                originalSkeletonLevel, originalSkeletonAdditive);
    }

    /**
     * 挂内存 appender 并静音冒泡。级别设为 DEBUG：#1/#2 的「已存在则跳过」是 debug 日志，
     * 级别不够会拿不到事件。未 {@code start()} 的 appender 不接收事件。
     */
    private Logger attachAppender(String loggerName, boolean isConfigLogger) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setAdditive(false);
        logger.setLevel(Level.DEBUG);
        if (isConfigLogger) {
            configAppender = appender;
        } else {
            skeletonAppender = appender;
        }
        return logger;
    }

    private void detachAppender(String loggerName, ListAppender<ILoggingEvent> appender,
                                Level levelToRestore, boolean additiveToRestore) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(levelToRestore);
        logger.setAdditive(additiveToRestore);
    }

    private List<ILoggingEvent> events() {
        List<ILoggingEvent> all = new ArrayList<>(configAppender.list);
        all.addAll(skeletonAppender.list);
        return all;
    }

    /** 指定级别的日志条数，按格式化后的消息做包含匹配（message 传 null 表示不限消息）。 */
    private long countLogs(Level level, String messageFragment) {
        return events().stream()
                .filter(e -> e.getLevel() == level)
                .filter(e -> messageFragment == null || e.getFormattedMessage().contains(messageFragment))
                .count();
    }

    /** schema 枚举桩：2 参 {@code queryForList} 是所有 runner 的唯一枚举入口。 */
    private void stubSchemas(List<String> schemas) {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(schemas);
    }

    /** 捕获所有 {@code execute} 入参，便于断言"某个 schema 有没有收到 DDL"。 */
    private List<String> captureExecuted() {
        List<String> executed = new ArrayList<>();
        doAnswer(invocation -> {
            executed.add(invocation.getArgument(0));
            return null;
        }).when(jdbcTemplate).execute(anyString());
        return executed;
    }

    /** 让包含 {@code marker} 的 {@code execute} 抛异常，模拟该 schema 迁移失败。 */
    private void failExecuteOn(String marker, RuntimeException error) {
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains(marker)) {
                throw error;
            }
            return null;
        }).when(jdbcTemplate).execute(anyString());
    }

    // ---------------------------------------------------------------- #1 feedback

    @Test
    void feedback_missingColumn_issuesAlterAndIndex() {
        stubSchemas(List.of("tenant_a"));
        // #1 用的是 queryForObject(..., Boolean.class, schema)，不是 3 参 queryForList；
        // 桩错重载会让"列不存在"分支被 null 走进，看似绿了其实测的是错路径。
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false);
        List<String> executed = captureExecuted();

        assertDoesNotThrow(() -> config.migrateRagSessionFeedbackColumn().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("ALTER TABLE tenant_a.rag_session")
                && sql.contains("ADD COLUMN feedback"));
        assertThat(executed).anyMatch(sql -> sql.contains("CREATE INDEX IF NOT EXISTS")
                && sql.contains("idx_tenant_a_session_feedback"));
        // 日志顺序：「发现 N 个租户 schema」必须早于「迁移完成」，否则运维读日志语义倒置
        int discovered = indexOfMessageContaining(configAppender.list, "发现");
        int finished = indexOfMessageContaining(configAppender.list, "迁移完成");
        assertTrue(discovered >= 0 && finished > discovered,
                "「发现 N 个租户 schema」必须打在「迁移完成」之前：" + messages(configAppender.list));
    }

    @Test
    void feedback_columnAlreadyExists_skipsAlterButStillIssuesIndex() {
        stubSchemas(List.of("tenant_a"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(true);
        List<String> executed = captureExecuted();

        assertDoesNotThrow(() -> config.migrateRagSessionFeedbackColumn().run(null));

        // 列已存在 → 不下发 ADD COLUMN，但索引两分支共用，仍要下发（否则该索引永远建不上）
        assertThat(executed).noneMatch(sql -> sql.contains("ADD COLUMN feedback"));
        assertThat(executed).anyMatch(sql -> sql.contains("CREATE INDEX IF NOT EXISTS")
                && sql.contains("idx_tenant_a_session_feedback"));
        // 跳过路径的 debug 日志是运维契约：级别 DEBUG、措辞不变
        assertThat(countLogs(Level.DEBUG, "已存在 feedback 列")).isEqualTo(1);

        // 收紧一（spec §4.3）：#1 现状没有白名单校验，非法名会直接拼进 SQL。
        // 收敛到骨架后必须"零 DDL + 一条跳过 warn"。骨架入场前本断言必然红。
        int beforeTightening = executed.size();
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false);

        assertDoesNotThrow(() -> config.migrateRagSessionFeedbackColumn().run(null));

        assertThat(executed.subList(beforeTightening, executed.size()))
                .as("非法 schema 名不得进入任何 DDL")
                .noneMatch(sql -> sql.contains("tenant_bad"));
    }

    @Test
    void feedback_firstSchemaFails_remainingSchemasStillMigrate() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false);
        failExecuteOn("tenant_first.", new RuntimeException("模拟权限不足"));
        List<String> executed = new ArrayList<>();
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("tenant_first.")) {
                throw new RuntimeException("模拟权限不足");
            }
            executed.add(sql);
            return null;
        }).when(jdbcTemplate).execute(anyString());

        assertDoesNotThrow(() -> config.migrateRagSessionFeedbackColumn().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
    }

    // ---------------------------------------------------------------- #2 user_id NOT NULL

    @Test
    void userIdNotNull_notYetNotNull_backfillsBeforeAlterNotNull() {
        stubSchemas(List.of("tenant_a"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false);
        List<String> executed = captureExecuted();

        assertDoesNotThrow(() -> config.migrateRagSessionUserIdNotNull().run(null));

        // 顺序颠倒会让 ALTER 直接失败（历史 NULL 行未回填）
        InOrder inOrder = inOrder(jdbcTemplate);
        inOrder.verify(jdbcTemplate).execute(contains("UPDATE tenant_a.rag_session SET user_id = 1 WHERE user_id IS NULL"));
        inOrder.verify(jdbcTemplate).execute(contains("ALTER TABLE tenant_a.rag_session ALTER COLUMN user_id SET NOT NULL"));
    }

    @Test
    void userIdNotNull_alreadyNotNull_issuesNoDdl() {
        stubSchemas(List.of("tenant_a"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(true);
        List<String> executed = captureExecuted();

        assertDoesNotThrow(() -> config.migrateRagSessionUserIdNotNull().run(null));

        assertThat(executed).isEmpty();
        assertThat(countLogs(Level.DEBUG, "已是 NOT NULL")).isEqualTo(1);

        // 收紧一（spec §4.3）：#2 现状同样没有白名单校验，收敛后非法名必须零 DDL。
        // 骨架入场前本断言必然红。
        int beforeTightening = executed.size();
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false);

        assertDoesNotThrow(() -> config.migrateRagSessionUserIdNotNull().run(null));

        assertThat(executed.subList(beforeTightening, executed.size()))
                .as("非法 schema 名不得进入任何 DDL")
                .noneMatch(sql -> sql.contains("tenant_bad"));
    }

    @Test
    void userIdNotNull_firstSchemaFails_remainingSchemasStillMigrate() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false);
        List<String> executed = new ArrayList<>();
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("tenant_first.")) {
                throw new RuntimeException("模拟权限不足");
            }
            executed.add(sql);
            return null;
        }).when(jdbcTemplate).execute(anyString());

        assertDoesNotThrow(() -> config.migrateRagSessionUserIdNotNull().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
    }

    // ---------------------------------------------------------------- #3 answer_eval_result

    @Test
    void answerEval_issuesFullDdlWithRlsAndGrant() {
        stubSchemas(List.of("tenant_a"));
        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);

        assertDoesNotThrow(() -> config.migrateAnswerEvalResultTable().run(null));

        // 整串提交（非逐条）：一次 execute 内含建表 / 索引 / RLS / 策略 / 授权
        verify(jdbcTemplate, times(1)).execute(executed.capture());
        String ddl = executed.getValue();
        assertThat(ddl).contains("CREATE TABLE IF NOT EXISTS tenant_a.answer_eval_result");
        assertThat(ddl).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(ddl).contains("FORCE ROW LEVEL SECURITY");
        assertThat(ddl).contains("CREATE POLICY");
        assertThat(ddl).contains("GRANT");
    }

    @Test
    void answerEval_illegalSchemaName_issuesNoDdl() {
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));

        assertDoesNotThrow(() -> config.migrateAnswerEvalResultTable().run(null));

        verify(jdbcTemplate, never()).execute(anyString());
        assertThat(countLogs(Level.WARN, "跳过非法 schema 名")).isEqualTo(1);

        // 收紧二（spec §4.3）：#3 现状白名单判正则在判空之前，null 名会抛 NPE 被整轮 catch
        // 吞掉 ⇒ 后续合法 schema 静默不迁移。收敛后 null 名只算一条跳过 warn、遍历继续。
        // 骨架入场前本断言必然红。
        List<String> schemasWithNull = listOfWithNull("tenant_second");
        stubSchemas(schemasWithNull);
        List<String> executed = captureExecuted();

        assertDoesNotThrow(() -> config.migrateAnswerEvalResultTable().run(null));

        assertThat(executed).noneMatch(sql -> sql.contains("null."));
        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }

    @Test
    void answerEval_ownerPrivilegeError_abortsWholeRoundWithSingleLog() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        failExecuteOn("tenant_first.", new RuntimeException("must be owner of table answer_eval_result"));

        assertDoesNotThrow(() -> config.migrateAnswerEvalResultTable().run(null));

        // 钉死现状：整轮 try 在 for 外层，第 1 个租户失败后第 2 个静默不迁移
        verify(jdbcTemplate, never()).execute(contains("tenant_second."));
        // 失败日志恰好 1 条、不含 schema 名（现状 :240/:242 的措辞形态）
        assertThat(countLogs(Level.WARN, null)).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
        assertNoSchemaNameInLogs();
    }

    // ---------------------------------------------------------------- #5 document_pipeline_state

    @Test
    void documentPipeline_issuesFullDdlWithRlsAndGrant() {
        stubSchemas(List.of("tenant_a"));
        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);

        assertDoesNotThrow(() -> config.migrateDocumentPipelineStateTable().run(null));

        verify(jdbcTemplate, times(1)).execute(executed.capture());
        String ddl = executed.getValue();
        assertThat(ddl).contains("CREATE TABLE IF NOT EXISTS tenant_a.document_pipeline_state");
        assertThat(ddl).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(ddl).contains("FORCE ROW LEVEL SECURITY");
        assertThat(ddl).contains("CREATE POLICY");
        assertThat(ddl).contains("GRANT");
    }

    @Test
    void documentPipeline_illegalSchemaName_issuesNoDdl() {
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));

        assertDoesNotThrow(() -> config.migrateDocumentPipelineStateTable().run(null));

        verify(jdbcTemplate, never()).execute(anyString());
        assertThat(countLogs(Level.WARN, "跳过非法 schema 名")).isEqualTo(1);

        // 收紧二（spec §4.3）：与 #3 同款——null 名触发 NPE 使整轮中断，后续 schema 静默不迁移。
        // 骨架入场前本断言必然红。
        stubSchemas(listOfWithNull("tenant_second"));
        List<String> executed = captureExecuted();

        assertDoesNotThrow(() -> config.migrateDocumentPipelineStateTable().run(null));

        assertThat(executed).noneMatch(sql -> sql.contains("null."));
        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }

    @Test
    void documentPipeline_ownerPrivilegeError_abortsWholeRoundWithSingleLog() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        failExecuteOn("tenant_first.", new RuntimeException("must be owner of table document_pipeline_state"));

        assertDoesNotThrow(() -> config.migrateDocumentPipelineStateTable().run(null));

        verify(jdbcTemplate, never()).execute(contains("tenant_second."));
        assertThat(countLogs(Level.WARN, null)).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
        assertNoSchemaNameInLogs();
    }

    // ---------------------------------------------------------------- #6 eval_regression_report

    @Test
    void evalRegression_executesSingleSourceDdlVerbatim() {
        stubSchemas(List.of("tenant_a"));
        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);

        assertDoesNotThrow(() -> config.migrateEvalRegressionReportTable().run(null));

        // 断言"单一 DDL 源未被绕开"：runner 必须原样下发 EvalRegressionReportDdl 的产物
        verify(jdbcTemplate).execute(executed.capture());
        assertThat(executed.getValue()).isEqualTo(EvalRegressionReportDdl.build("tenant_a"));
    }

    @Test
    void evalRegression_illegalSchemaName_isSkipped() {
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));

        assertDoesNotThrow(() -> config.migrateEvalRegressionReportTable().run(null));

        verify(jdbcTemplate, never()).execute(anyString());
        assertThat(countLogs(Level.WARN, "跳过非法 schema 名")).isEqualTo(1);
    }

    @Test
    void evalRegression_ownerPrivilegeError_warnsAndContinues() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        failExecuteOn("tenant_first.", new RuntimeException("must be owner of table eval_regression_report"));
        List<String> executed = captureExecutedAfterFailure("tenant_first.");

        assertDoesNotThrow(() -> config.migrateEvalRegressionReportTable().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
        assertThat(countLogs(Level.WARN, null)).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }

    // ---------------------------------------------------------------- #7 vector_store 关 RLS

    @Test
    void vectorStoreDisableRls_issuesTwoStatementsInOrder() {
        stubSchemas(List.of("tenant_a"));

        assertDoesNotThrow(() -> config.migrateVectorStoreDisableRls().run(null));

        InOrder inOrder = inOrder(jdbcTemplate);
        inOrder.verify(jdbcTemplate).execute(
                "ALTER TABLE tenant_a.vector_store DISABLE ROW LEVEL SECURITY");
        inOrder.verify(jdbcTemplate).execute(
                "ALTER TABLE tenant_a.vector_store NO FORCE ROW LEVEL SECURITY");
        verify(jdbcTemplate, times(2)).execute(anyString());
    }

    @Test
    void vectorStoreDisableRls_noTenantSchema_issuesNothing() {
        stubSchemas(List.of());

        assertDoesNotThrow(() -> config.migrateVectorStoreDisableRls().run(null));

        verify(jdbcTemplate, never()).execute(anyString());
    }

    @Test
    void vectorStoreDisableRls_ownerPrivilegeError_warnsAndContinues() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        failExecuteOn("tenant_first.", new RuntimeException("must be owner of table vector_store"));
        List<String> executed = captureExecutedAfterFailure("tenant_first.");

        assertDoesNotThrow(() -> config.migrateVectorStoreDisableRls().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
        assertThat(countLogs(Level.WARN, null)).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }

    // ---------------------------------------------------------------- #8 workflow

    @Test
    void workflow_executesSingleSourceDdlVerbatim() {
        stubSchemas(List.of("tenant_a"));
        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);

        assertDoesNotThrow(() -> config.migrateWorkflowTables().run(null));

        // 断言"单一 DDL 源未被绕开"：与新建租户共用 WorkflowDdl，不得另抄一份
        verify(jdbcTemplate).execute(executed.capture());
        assertThat(executed.getValue()).isEqualTo(WorkflowDdl.build("tenant_a"));
    }

    @Test
    void workflow_illegalSchemaName_isSkipped() {
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));

        assertDoesNotThrow(() -> config.migrateWorkflowTables().run(null));

        verify(jdbcTemplate, never()).execute(anyString());
        assertThat(countLogs(Level.WARN, "跳过非法 schema 名")).isEqualTo(1);
    }

    @Test
    void workflow_ownerPrivilegeError_warnsWithDbaGuidance() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        failExecuteOn("tenant_first.", new RuntimeException("must be owner of table workflow_definition"));
        List<String> executed = captureExecutedAfterFailure("tenant_first.");

        assertDoesNotThrow(() -> config.migrateWorkflowTables().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
        // 运维指引（需 DBA 以 superuser 执行 V6）是该 runner 独有的日志内容，不得在收敛中丢失
        assertThat(countLogs(Level.WARN, "DBA")).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }

    // ---------------------------------------------------------------- #9 publish_status 回填

    @Test
    void publishStatusBackfill_usesUpdateNotExecute() {
        stubSchemas(List.of("tenant_a"));
        when(jdbcTemplate.update(anyString())).thenReturn(3);

        assertDoesNotThrow(() -> config.migratePublishStatusBackfill().run(null));

        // DML 走 update 不走 execute：company_rag_app 有 DML 权限，生产才能真正生效
        verify(jdbcTemplate).update(contains("SET publish_status = 'PUBLISHED'"));
        verify(jdbcTemplate).update(contains("WHERE status = 2 AND publish_status = 'NONE'"));
        verify(jdbcTemplate, never()).execute(anyString());
    }

    @Test
    void publishStatusBackfill_zeroRowsUpdated_logsNoInfo() {
        stubSchemas(List.of("tenant_a"));
        when(jdbcTemplate.update(anyString())).thenReturn(0);

        assertDoesNotThrow(() -> config.migratePublishStatusBackfill().run(null));

        // 回填 0 行不打逐 schema 的 info，避免每次启动刷无意义日志
        assertThat(countLogs(Level.INFO, "回填 publish_status=PUBLISHED 共")).isZero();
    }

    @Test
    void publishStatusBackfill_nonOwnerError_stillWarnsAndContinues() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        List<String> updated = new ArrayList<>();
        when(jdbcTemplate.update(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("tenant_first.")) {
                // 刻意用非权限类异常：只有这样才能把 #9 的"一律 warn"与其余 runner 的
                // "权限类才降级"区分开，否则两种策略输出相同、测试失去判别力
                throw new RuntimeException("relation does not exist");
            }
            updated.add(sql);
            return 1;
        });

        assertDoesNotThrow(() -> config.migratePublishStatusBackfill().run(null));

        assertThat(updated).anyMatch(sql -> sql.contains("tenant_second."));
        assertThat(countLogs(Level.WARN, null)).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }

    // ---------------------------------------------------------------- #10 approver_group

    @Test
    void approverGroup_executesSingleSourceDdlVerbatim() {
        stubSchemas(List.of("tenant_a"));
        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);

        assertDoesNotThrow(() -> config.migrateApproverGroupTables().run(null));

        // 单一 DDL 源：与新建租户共用 ApproverGroupDdl，不得另抄一份。
        // 整串必须含 RLS + GRANT —— 缺了就是「表建好但 company_rag_app 无权限」的半残租户。
        verify(jdbcTemplate).execute(executed.capture());
        String ddl = executed.getValue();
        assertThat(ddl).isEqualTo(ApproverGroupDdl.build("tenant_a"));
        assertThat(ddl).contains("FORCE ROW LEVEL SECURITY");
        assertThat(ddl).contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a.approver_group_member TO company_rag_app");
    }

    @Test
    void approverGroup_illegalSchemaName_isSkipped() {
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));

        assertDoesNotThrow(() -> config.migrateApproverGroupTables().run(null));

        verify(jdbcTemplate, never()).execute(anyString());
        assertThat(countLogs(Level.WARN, "跳过非法 schema 名")).isEqualTo(1);
    }

    @Test
    void approverGroup_ownerPrivilegeError_warnsWithDbaGuidance() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        failExecuteOn("tenant_first.", new RuntimeException("must be owner of table approver_group"));
        List<String> executed = captureExecutedAfterFailure("tenant_first.");

        assertDoesNotThrow(() -> config.migrateApproverGroupTables().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
        // P5 的运维指引（需 DBA 以 superuser 执行 V11）是本 runner 独有日志内容，不得丢失
        assertThat(countLogs(Level.WARN, "DBA")).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }

    // ---------------------------------------------------------------- 辅助

    /** 构造含 null 元素的 schema 列表（模拟 information_schema 返回脏数据）。 */
    private List<String> listOfWithNull(String legalSchema) {
        return Arrays.asList(null, legalSchema);
    }

    /**
     * 整轮中断的两个 runner（#3/#5）失败日志不含 schema 名——这是现状措辞，
     * 用"任一日志片段都不包含租户名"来锚定，避免收敛时误把 schema 名加进降级日志。
     */
    private void assertNoSchemaNameInLogs() {
        assertThat(messages(events()))
                .allSatisfy(msg -> assertThat(msg).doesNotContain("tenant_first").doesNotContain("tenant_second"));
    }

    /** 失败注入的同时捕获成功 schema 的 DDL，用于断言"其余租户仍被迁移"。 */
    private List<String> captureExecutedAfterFailure(String failingMarker) {
        List<String> executed = new ArrayList<>();
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains(failingMarker)) {
                throw new RuntimeException("must be owner of table");
            }
            executed.add(sql);
            return null;
        }).when(jdbcTemplate).execute(anyString());
        return executed;
    }

    private int indexOfMessageContaining(List<ILoggingEvent> events, String fragment) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).getFormattedMessage().contains(fragment)) {
                return i;
            }
        }
        return -1;
    }

    private List<String> messages(List<ILoggingEvent> events) {
        return events.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
