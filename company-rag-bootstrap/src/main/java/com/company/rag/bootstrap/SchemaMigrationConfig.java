package com.company.rag.bootstrap;

import com.company.rag.common.constant.ApproverGroupDdl;
import com.company.rag.common.constant.EvalRegressionReportDdl;
import com.company.rag.common.constant.WorkflowDdl;
import com.company.rag.bootstrap.TenantSchemaMigration.FailureReporter;
import com.company.rag.bootstrap.TenantSchemaMigration.Outcome;
import com.company.rag.bootstrap.TenantSchemaMigration.Reporters;
import com.company.rag.bootstrap.TenantSchemaMigration.Result;
import com.company.rag.bootstrap.TenantSchemaMigration.Spec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static com.company.rag.bootstrap.TenantSchemaMigration.EnumerationFailure.*;
import static com.company.rag.bootstrap.TenantSchemaMigration.OwnerPolicy.*;
import static com.company.rag.bootstrap.TenantSchemaMigration.SchemaFailure.*;

/**
 * 数据库 Schema 迁移配置
 * 
 * 用于在应用启动时自动执行必要的表结构变更（如添加新列）
 * 本项目未启用 Flyway，本类是存量环境表结构变更的启动兜底通道
 * 
 * <p>9 个 runner 的「枚举 tenant_% schema → 白名单校验 → 逐 schema 执行 → 失败处置」流程形状
 * 全部由 {@link TenantSchemaMigration} 承载；本类只声明各自的 SQL、策略开关与日志措辞。
 * 策略开关取值与 spec §2.2 的取值表逐格对应，<b>任何一格改动都是行为改动</b>，须走独立评审。</p>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class SchemaMigrationConfig {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 为所有租户 schema 中的 rag_session 表添加 feedback 列
     * 
     * feedback 列用于记录用户对会话的反馈（👍/👎）
     * -1 = 👎, 0 = 未标记，1 = 👍
     */
    @Bean
    public ApplicationRunner migrateRagSessionFeedbackColumn() {
        return args -> {
            log.info("开始执行 rag_session 表 feedback 列迁移...");
            // 枚举失败吞掉不阻断启动（已有数据不影响核心功能）；单租户失败继续下一个
            Result result = runMigration(new Spec("rag_session.feedback", CONTINUE, DOWNGRADE, SWALLOW),
                    schemaName -> {
                        if (feedbackColumnExists(schemaName)) {
                            log.debug("Schema [{}] 的 rag_session 表已存在 feedback 列，跳过", schemaName);
                            // 索引在两分支之外共用：存量 schema（列已存在）重跑时同样要建上索引，
                            // 否则该索引永远建不上
                            createSessionFeedbackIndex(schemaName);
                            return Outcome.skipped();
                        }
                        // 添加 feedback 列（NOT NULL + DEFAULT 0，避免影响现有数据）
                        jdbcTemplate.execute(String.format(
                                "ALTER TABLE %s.rag_session ADD COLUMN feedback SMALLINT NOT NULL DEFAULT 0",
                                schemaName));
                        log.info("Schema [{}] 的 rag_session 表成功添加 feedback 列", schemaName);
                        createSessionFeedbackIndex(schemaName);
                        return Outcome.migrated();
                    },
                    new Reporters(
                            // CREATE INDEX 无属主权限属预期噪音（索引已存在时重放），降级为 warn
                            downgradeFailureReporter(
                                    "Schema [{}] 的 feedback 列迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}",
                                    "Schema [{}] 的 feedback 列迁移失败：{}"),
                            e -> log.error("rag_session 表 feedback 列迁移失败：{}", e.getMessage(), e),
                            // 「发现 N 个租户 schema」必须打在全部 DDL 日志之前，故走枚举成功回调
                            rawSchemas -> log.info("发现 {} 个租户 schema: {}", rawSchemas.size(), rawSchemas)));
            logSummary(result, "rag_session 表 feedback 列迁移完成：成功 {} 个，跳过 {} 个",
                    result.processed(), result.skipped());
        };
    }

    /** rag_session.feedback 列是否已存在。SQL 是 {@code SELECT EXISTS(...)}，恒返回一行，列不存在时为 false。 */
    private boolean feedbackColumnExists(String schemaName) {
        Boolean columnExists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (" +
                "  SELECT 1 FROM information_schema.columns " +
                "  WHERE table_schema = ? AND table_name = 'rag_session' AND column_name = 'feedback'" +
                ")",
                Boolean.class, schemaName);
        return columnExists != null && columnExists;
    }

    private void createSessionFeedbackIndex(String schemaName) {
        jdbcTemplate.execute(String.format(
                "CREATE INDEX IF NOT EXISTS idx_%s_session_feedback ON %s.rag_session(feedback)",
                schemaName, schemaName));
    }

    /**
     * 将 rag_session 表的 user_id 列收紧为 NOT NULL
     * 
     * 应用层三条写入路径（ChatController / ChatRouter / RagSearchServiceImpl）
     * 均已保证 user_id 非空（null 时兜底用户 1），因此 DB 层应收紧约束以一致兜底。
     * 历史可能存在 NULL 行，需先回填为兜底用户 1，再 SET NOT NULL，否则 ALTER 会失败。
     */
    @Bean
    public ApplicationRunner migrateRagSessionUserIdNotNull() {
        return args -> {
            log.info("开始执行 rag_session 表 user_id NOT NULL 迁移...");
            Result result = runMigration(new Spec("rag_session.user_id", CONTINUE, DOWNGRADE, SWALLOW),
                    schemaName -> {
                        if (userIdIsNotNull(schemaName)) {
                            log.debug("Schema [{}] 的 rag_session.user_id 已是 NOT NULL，跳过", schemaName);
                            return Outcome.skipped();
                        }
                        // 回填历史 NULL 行（与代码兜底逻辑一致，使用用户 1）
                        jdbcTemplate.execute(String.format(
                                "UPDATE %s.rag_session SET user_id = 1 WHERE user_id IS NULL",
                                schemaName));
                        // 收紧为 NOT NULL
                        jdbcTemplate.execute(String.format(
                                "ALTER TABLE %s.rag_session ALTER COLUMN user_id SET NOT NULL",
                                schemaName));
                        log.info("Schema [{}] 的 rag_session.user_id 已收紧为 NOT NULL", schemaName);
                        return Outcome.migrated();
                    },
                    Reporters.of(
                            // 无表属主权限时 ALTER 必然失败，属预期噪音（列已由 superuser 建好），降级为 warn
                            downgradeFailureReporter(
                                    "Schema [{}] 的 user_id NOT NULL 迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}",
                                    "Schema [{}] 的 user_id NOT NULL 迁移失败：{}"),
                            e -> log.error("rag_session.user_id NOT NULL 迁移失败：{}", e.getMessage(), e)));
            logSummary(result, "rag_session.user_id NOT NULL 迁移完成：成功 {} 个，跳过 {} 个",
                    result.processed(), result.skipped());
        };
    }

    /**
     * rag_session.user_id 是否已是 NOT NULL。
     *
     * <p>与 {@link #feedbackColumnExists} 的 {@code SELECT EXISTS(...)} 语义<b>不同</b>、不得统一：
     * 本 SQL 在列不存在时返回零行，{@code queryForObject} 抛 {@code EmptyResultDataAccessException}
     * ⇒ 中断该 schema 的迁移、其余 schema 继续。这是既有行为，本轮不修。</p>
     */
    private boolean userIdIsNotNull(String schemaName) {
        Boolean isNotNull = jdbcTemplate.queryForObject(
                "SELECT is_nullable = 'NO' FROM information_schema.columns " +
                "WHERE table_schema = ? AND table_name = 'rag_session' AND column_name = 'user_id'",
                Boolean.class, schemaName);
        return Boolean.TRUE.equals(isNotNull);
    }

    /**
     * 为所有租户 schema 幂等创建 answer_eval_result 表、索引并启用 RLS
     * （与 rag_session 一致：tenant_id = current_tenant_id()）。
     */
    @Bean
    public ApplicationRunner migrateAnswerEvalResultTable() {
        return args -> {
            log.info("开始执行 answer_eval_result 表迁移...");
            // ABORT 钉住现状「整轮 try 在 for 外层」：一个租户失败即终止其余租户。
            // 这是已知缺陷（spec §8-X1），本轮只锚定不修，改动需独立评审。
            Result result = runMigration(new Spec("answer_eval_result", ABORT, DOWNGRADE, SWALLOW),
                    wholeDdlAction(ANSWER_EVAL_RESULT_DDL::formatted),
                    // 两个回调均忽略 schemaName：现状是「整轮单条、不含 schema 名」，每次失败恰好 1 条
                    Reporters.of(
                            roundScopedDowngradeReporter(
                                    "answer_eval_result 表迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}",
                                    "answer_eval_result 表迁移失败：{}"),
                            e -> log.error("answer_eval_result 表迁移失败：{}", e.getMessage(), e)));
            logSummary(result, "answer_eval_result 表迁移完成：处理 {} 个 schema", result.processed());
        };
    }

    /**
     * 为所有租户 schema 幂等创建 tool_approval_request 表、索引并启用 RLS
     * （审批门功能依赖；与 answer_eval_result 同款 RLS：tenant_id = current_tenant_id()）。
     *
     * <p>审批异步化（方案 C 图挂起 + 框架原生 HITL）为该表新增 7 列。存量表的
     * {@code CREATE TABLE IF NOT EXISTS} 是 no-op，新增列必须靠 {@code ADD COLUMN IF NOT EXISTS}
     * 落地（先例见 {@code WorkflowDdl.java:75-76}）。</p>
     *
     * <p>执行路径三条硬约束（缺一即静默失败）：</p>
     * <ol>
     *   <li><b>per-schema try/catch</b>：单个租户失败不中断其余租户，循环结束后统一 fail-fast；</li>
     *   <li><b>逐条 execute</b>：整串提交无法定位失败语句；</li>
     *   <li><b>列存在性校验</b>：迁移后查 {@code information_schema.columns} 断言 7 个新列齐全，
     *       缺失即抛异常终止启动——本 runner 属阻断性迁移，<b>不适用</b>骨架的「无表属主权限」
     *       warn 降级（降级会导致列没加上却启动成功，首次 GRAPH 落单才炸），故用
     *       {@code OwnerPolicy.STRICT}。</li>
     * </ol>
     */
    @Bean
    public ApplicationRunner migrateToolApprovalTable() {
        return args -> {
            log.info("开始执行 tool_approval_request 表迁移...");
            Spec spec = new Spec("tool_approval_request", CONTINUE, STRICT, FAIL_FAST);
            Result result = runMigration(spec,
                    schemaName -> {
                        for (String statement : toolApprovalMigrationStatements(schemaName)) {
                            jdbcTemplate.execute(statement);
                        }
                        assertToolApprovalColumnsPresent(schemaName);
                        return Outcome.migrated();
                    },
                    Reporters.of(
                            // 单个租户失败不中断其余租户；循环结束后统一 fail-fast
                            (schemaName, e, owner) -> log.error("Schema [{}] 的 tool_approval_request 迁移失败：{}",
                                    schemaName, e.getMessage(), e),
                            e -> log.error("tool_approval_request 表迁移失败：{}", e.getMessage(), e)));
            log.info("tool_approval_request 表迁移完成：成功 {} 个，失败 {} 个", result.processed(), result.failedSchemas().size());
            // 审批门属阻断功能：缺列会让首次 GRAPH 落单直接失败，必须让启动失败而非带病运行。
            // 抛点必须在汇总日志之后，否则该条日志消失。
            TenantSchemaMigration.throwIfFailed(spec, result);
        };
    }

    /** 审批表迁移新增的 8 列（与 tenant 模块 buildCreateTableSql 的同名 ALTER 保持同一份列集合）。 */
    private static final List<String> TOOL_APPROVAL_NEW_COLUMNS = List.of(
            "tool_call_id", "thread_id", "approval_mode",
            "resume_state", "resume_attempts", "resume_epoch", "resume_started_at", "query_text");

    /**
     * 组装单个 schema 的 tool_approval_request 迁移语句列表（逐条执行，失败可定位）。
     * 用 {@code %1$s} 单实参复用，与既有风格一致。
     *
     * <p><b>方法名是契约</b>：{@code ToolApprovalDdlConsistencyTest} 按名反射调用本方法，
     * 不得改名或改成字段。</p>
     */
    private List<String> toolApprovalMigrationStatements(String schemaName) {
        return java.util.Arrays.stream(TOOL_APPROVAL_DDL.formatted(schemaName).split(";"))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    /**
     * 断言 7 个新列全部落地；缺失即抛异常（由上层汇总后 fail-fast）。
     * 用于拦截「ALTER 被跳过 / 无权限降级」导致的静默缺列。
     */
    private void assertToolApprovalColumnsPresent(String schemaName) {
        List<String> actual = jdbcTemplate.queryForList(
                "SELECT column_name FROM information_schema.columns " +
                "WHERE table_schema = ? AND table_name = 'tool_approval_request'",
                String.class, schemaName);
        List<String> missing = TOOL_APPROVAL_NEW_COLUMNS.stream().filter(c -> !actual.contains(c)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Schema [" + schemaName + "] 的 tool_approval_request 缺少列：" + missing);
        }
    }

    /**
     * 收敛 9 处重复的骨架构造 + 执行样板。只消样板，不给任何策略默认值——
     * 策略仍须在每个 runner 内显式声明，便于与 spec §2.2 取值表逐格核对。
     */
    private Result runMigration(Spec spec, TenantSchemaMigration.Action action, Reporters reporters) {
        return new TenantSchemaMigration(jdbcTemplate, spec, action, reporters).run();
    }

    /** 整串 DDL 一次性下发的 Action（#3/#5/#6/#8）；#7 两条 ALTER、#9 是 DML，不走本方法。 */
    private TenantSchemaMigration.Action wholeDdlAction(java.util.function.Function<String, String> ddl) {
        return schemaName -> {
            jdbcTemplate.execute(ddl.apply(schemaName));
            return Outcome.migrated();
        };
    }

    /**
     * 仅当骨架走完正常流程时打印汇总日志：枚举失败或 ABORT 提前中断时，现状的汇总日志位于
     * try 内不会打印，故 {@code completed=false} 必须跳过（spec 硬约束 9）。
     */
    private void logSummary(Result result, String template, Object... args) {
        if (result.completed()) {
            log.info(template, args);
        }
    }

    /**
     * 「按 schema 上报 + 权限类降级 warn」的失败回调（#1/#2/#6/#7/#8）。
     * 只收敛 if/else 形状，两条日志的措辞与参数仍由调用方给出，不把 5 条不同的运维日志统一掉；
     * #4 用 STRICT、#9 用 ALWAYS_WARN，均不走本方法。
     */
    private FailureReporter downgradeFailureReporter(String warnTemplate, String errorTemplate) {
        return (schemaName, e, owner) -> {
            if (owner) {
                log.warn(warnTemplate, schemaName, e.getMessage());
            } else {
                log.error(errorTemplate, schemaName, e.getMessage());
            }
        };
    }

    /**
     * 「整轮单条、不含 schema 名」的失败回调（#3/#5 专用）：两者现状的 try/catch 在 for 外层，
     * 失败日志只一条、不带 schema 名且 error 带堆栈，参数形态与
     * {@link #downgradeFailureReporter} 不同，<b>不得合并</b>。
     */
    private FailureReporter roundScopedDowngradeReporter(String warnTemplate, String errorTemplate) {
        return (schemaName, e, owner) -> {
            if (owner) {
                log.warn(warnTemplate, e.getMessage());
            } else {
                log.error(errorTemplate, e.getMessage(), e);
            }
        };
    }

    /**
     * 为所有租户 schema 幂等创建 document_pipeline_state 表、索引并启用 RLS。
     *
     * 文档入库异步分步 ETL 依赖该表（DocumentPipelineServiceImpl.submitUpload 会首先写
     * PENDING 状态）；V4 迁移只对当次执行时的存量 schema 建表，之后新建的 schema 若缺表，
     * 该租户上传文档会在插入状态时抛 "relation does not exist" 且留下孤儿 document 记录。
     * 本启动迁移为所有缺表的 schema 兜底补建（与答案评估/审批门同类机制）。
     */
    @Bean
    public ApplicationRunner migrateDocumentPipelineStateTable() {
        return args -> {
            log.info("开始执行 document_pipeline_state 表迁移...");
            // 与 answer_eval_result 同款 ABORT：钉住现状整轮中断，改动需独立评审（spec §8-X1）
            Result result = runMigration(new Spec("document_pipeline_state", ABORT, DOWNGRADE, SWALLOW),
                    wholeDdlAction(DOCUMENT_PIPELINE_STATE_DDL::formatted),
                    Reporters.of(
                            roundScopedDowngradeReporter(
                                    "document_pipeline_state 表迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}",
                                    "document_pipeline_state 表迁移失败：{}"),
                            e -> log.error("document_pipeline_state 表迁移失败：{}", e.getMessage(), e)));
            logSummary(result, "document_pipeline_state 表迁移完成：处理 {} 个 schema", result.processed());
        };
    }

    /**
     * 为所有租户 schema 幂等创建 eval_regression_report 表、索引并启用 RLS。
     *
     * 回归评估快照表（与 answer_eval_result 同类机制，spec §3.2.3）：对存量租户兜底补建，
     * 新建租户则由 TenantServiceImpl.createTenantSchema 直接渲染同一 DDL（单一来源 EvalRegressionReportDdl）。
     */
    @Bean
    public ApplicationRunner migrateEvalRegressionReportTable() {
        return args -> {
            log.info("开始执行 eval_regression_report 表迁移...");
            Result result = runMigration(new Spec("eval_regression_report", CONTINUE, DOWNGRADE, PROPAGATE),
                    wholeDdlAction(EvalRegressionReportDdl::build),
                    Reporters.of(
                            // 权限缺失（表已由 superuser 建好、应用身份无权重放 DDL）为预期噪音，降级为 warn；
                            // 真正建表失败的可见性需保留，继续处理下一个 schema，不中断整体迁移
                            downgradeFailureReporter(
                                    "Schema [{}] 的 eval_regression_report 表迁移跳过（无表属主 DDL 权限，结构已由迁移/部署方建好）：{}",
                                    "Schema [{}] 的 eval_regression_report 表迁移失败：{}"),
                            // PROPAGATE 下骨架不回调本回调：枚举失败现状无任何日志，异常直接冒泡
                            e -> { }));
            log.info("eval_regression_report 表迁移完成：处理 {} 个 schema", result.processed());
        };
    }

    /**
     * 关闭所有租户 schema 中 vector_store 的 RLS，修复非属主角色检索恒空。
     *
     * <p>vector_store 的既定隔离机制是 Schema 隔离，不使用 RLS（见 V1 迁移与
     * TenantServiceImpl.createTenantSchema 的注释）。但历史操作把这批表置于
     * 「ENABLE ROW LEVEL SECURITY + 零策略」状态：V1 只 DROP POLICY 未 disable RLS，
     * 而 PostgreSQL 下「RLS 启用 + 无策略」会让非特权角色看不到任何行。
     * 本地/CI 用 superuser 连接可绕过 RLS，故缺陷被掩盖；生产应用用户
     * company_rag_app（非 superuser、无 bypassrls）的检索会静默返回空。</p>
     *
     * <p>跨租户隔离由 Schema 隔离 + TenantSqlHelper 表名白名单 + V2 的 schema USAGE
     * 授权承担，不依赖此处 RLS，故关闭它不降低隔离强度。</p>
     */
    @Bean
    public ApplicationRunner migrateVectorStoreDisableRls() {
        return args -> {
            log.info("开始执行 vector_store 关闭 RLS 迁移...");
            Result result = runMigration(new Spec("vector_store", CONTINUE, DOWNGRADE, PROPAGATE),
                    schemaName -> {
                        // 两条语句对已置位的表都是 no-op，可重复执行；
                        // NO FORCE 与 V1 迁移保持一致，消除残留 force 标志的状态歧义
                        jdbcTemplate.execute("ALTER TABLE " + schemaName
                                + ".vector_store DISABLE ROW LEVEL SECURITY");
                        jdbcTemplate.execute("ALTER TABLE " + schemaName
                                + ".vector_store NO FORCE ROW LEVEL SECURITY");
                        return Outcome.migrated();
                    },
                    Reporters.of(
                            // 无表属主权限时 ALTER ... RLS 必然失败，属预期噪音，降级为 warn；
                            // 失败则继续处理下一个 schema，不中断整体迁移
                            downgradeFailureReporter(
                                    "Schema [{}] 的 vector_store 关闭 RLS 跳过（无表属主权限，RLS 状态已由迁移/部署方处理）：{}",
                                    "Schema [{}] 的 vector_store 关闭 RLS 失败：{}"),
                            e -> { }));
            log.info("vector_store 关闭 RLS 迁移完成：处理 {} 个 schema", result.processed());
        };
    }

    /**
     * 存量租户补齐工作流两张表（含审批可读性两列与并发去重索引）。
     *
     * <p>workflow 两表此前只在新建租户时创建（TenantServiceImpl.buildWorkflowTableSql 仅在
     * createTenantSchema 调用），V4/V5 均未建，存量租户点审批会直接 relation does not exist。
     * 本 runner 是存量环境的实际生效路径（Flyway 已 exclude，V6 只是 DBA 手动通道）。</p>
     *
     * <p>DDL 与新建租户走同一来源 {@link WorkflowDdl}，故已含 decision_reason / document_id 两列
     * 与 {@code idx_<schema>_wf_task_pending_doc} 部分唯一索引；对已建表 schema 重放全部为
     * IF NOT EXISTS / DROP+CREATE POLICY，幂等。</p>
     */
    @Bean
    public ApplicationRunner migrateWorkflowTables() {
        return args -> {
            log.info("开始执行 workflow 表迁移...");
            Result result = runMigration(new Spec("workflow", CONTINUE, DOWNGRADE, PROPAGATE),
                    wholeDdlAction(WorkflowDdl::build),
                    Reporters.of(
                            // 建表失败的可见性必须保留：缺表会让该租户点审批直接报错
                            downgradeFailureReporter(
                                    "Schema [{}] 的 workflow 表迁移跳过（无表属主 DDL 权限，需 DBA 以 superuser 执行 V6）：{}",
                                    "Schema [{}] 的 workflow 表迁移失败：{}"),
                            e -> { }));
            log.info("workflow 表迁移完成：处理 {} 个 schema", result.processed());
        };
    }

    /**
     * 存量租户补齐审批分组两表（spec §3.3 表第 2 行）。
     *
     * <p>分组两表此前只在新建租户时创建（TenantServiceImpl.buildApproverGroupTableSql），
     * 存量租户点分组管理会直接 relation does not exist。与 workflow runner 同款：
     * DDL 单一来源 ApproverGroupDdl，非属主时降级 warn 并由 DBA 手工补 V11（spec §8 P5）。</p>
     *
     * <p>workflow_approval_task 的新列不在本 runner：它属于 workflow 表自身结构，
     * 由 migrateWorkflowTables 重放 WorkflowDdl 的 ALTER 段负责，两者不重复建同一张表。</p>
     */
    @Bean
    public ApplicationRunner migrateApproverGroupTables() {
        return args -> {
            log.info("开始执行 approver_group 表迁移...");
            Result result = runMigration(new Spec("approver_group", CONTINUE, DOWNGRADE, PROPAGATE),
                    wholeDdlAction(ApproverGroupDdl::build),
                    Reporters.of(
                            downgradeFailureReporter(
                                    "Schema [{}] 的审批分组表迁移跳过（无表属主 DDL 权限，需 DBA 以 superuser 执行 V11）：{}",
                                    "Schema [{}] 的审批分组表迁移失败：{}"),
                            e -> { }));
            log.info("approver_group 表迁移完成：处理 {} 个 schema", result.processed());
        };
    }

    /**
     * 免审模式历史数据回填：已向量化但发布态停留在 NONE → 收敛为 PUBLISHED。
     *
     * <p>publish_status 列上线前的存量已入库文档（status=2）语义上就是「已发布可检索」，
     * 不回填会让它们在新发布态判定下变成「未发布」，检索可见性发生倒退。</p>
     */
    @Bean
    public ApplicationRunner migratePublishStatusBackfill() {
        return args -> {
            log.info("开始执行 rag_document.publish_status 回填...");
            Result result = runMigration(new Spec("rag_document.publish_status", CONTINUE, ALWAYS_WARN, PROPAGATE),
                    schemaName -> {
                        // ⚠️ 已知缺口（2026-12-01，存量 0 条时暂缓修复，仅留痕）：
                        // 本 UPDATE 是裸 jdbcTemplate，执行前未 SET app.tenant_id。所有 tenant_* 的
                        // rag_document 均为 FORCE RLS + 策略 tenant_id = current_tenant_id()，
                        // 未设租户身份时 current_tenant_id()=0，本语句实测更新 0 行且不报错，
                        // 与下方 "updated > 0 才 info" 组合后会静默跳过，运维无从察觉。
                        // 一旦库里出现 status=2 AND publish_status='NONE' 的存量（老库升级/备份恢复），
                        // 必须改为：先 SELECT id FROM public.sys_tenant WHERE schema_name=? 拿 tenant_id
                        //（不要用 tenant_code 拼 'tenant_'+code，实测 HufuInSky→tenant_hufuinsky 大小写不一致），
                        // 再在同一 ConnectionCallback 上 SET app.tenant_id=<id> → UPDATE → finally SET app.tenant_id=0
                        //（不用 RESET，见 ff4bd6c）。详见 sql/migrations/README.md 已知缺口 #4。
                        // UPDATE 是 DML 不是 DDL，company_rag_app 有权限，生产也能真正生效
                        int updated = jdbcTemplate.update("UPDATE " + schemaName
                                + ".rag_document SET publish_status = 'PUBLISHED' "
                                + "WHERE status = 2 AND publish_status = 'NONE'");
                        if (updated > 0) {
                            log.info("Schema [{}] 回填 publish_status=PUBLISHED 共 {} 行", schemaName, updated);
                        }
                        return Outcome.migrated();
                    },
                    Reporters.of(
                            // ALWAYS_WARN：不做权限判定（owner 恒为 false），缺列（V5 未执行）或缺表属
                            // 环境问题，一律记录后继续下一个 schema，不中断启动
                            (schemaName, e, owner) -> log.warn("Schema [{}] 的 publish_status 回填跳过：{}",
                                    schemaName, e.getMessage()),
                            e -> { }));
            log.info("rag_document.publish_status 回填完成：处理 {} 个 schema", result.processed());
        };
    }

    /**
     * answer_eval_result 的建表 + 索引 + RLS + 授权 DDL（{@code %1$s} 为 schema 名）。
     *
     * <p>仍是本文件内的唯一副本，未新建 {@code *Ddl} 类——骨架含 DDL 会变成第 4 份 DDL 源。</p>
     */
    private static final String ANSWER_EVAL_RESULT_DDL = """
            CREATE TABLE IF NOT EXISTS %1$s.answer_eval_result (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                session_row_id BIGINT,
                query TEXT,
                context TEXT,
                answer TEXT,
                pass BOOLEAN NOT NULL,
                score DOUBLE PRECISION NOT NULL,
                relevancy_score DOUBLE PRECISION NOT NULL DEFAULT 0,
                correctness_score DOUBLE PRECISION NOT NULL DEFAULT 0,
                faithfulness_score DOUBLE PRECISION NOT NULL DEFAULT 0,
                source VARCHAR(16) NOT NULL,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            CREATE INDEX IF NOT EXISTS idx_%1$s_answer_eval_tenant_time
                ON %1$s.answer_eval_result (tenant_id, create_time DESC);
            ALTER TABLE %1$s.answer_eval_result ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.answer_eval_result FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_answer_eval ON %1$s.answer_eval_result;
            CREATE POLICY tenant_isolation_answer_eval ON %1$s.answer_eval_result
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.answer_eval_result TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.answer_eval_result_id_seq TO company_rag_app;
            """;

    /** document_pipeline_state 的建表 + 索引 + RLS + 授权 DDL（{@code %1$s} 为 schema 名）。 */
    private static final String DOCUMENT_PIPELINE_STATE_DDL = """
            CREATE TABLE IF NOT EXISTS %1$s.document_pipeline_state (
                task_id UUID PRIMARY KEY,
                document_id BIGINT NOT NULL,
                tenant_id BIGINT NOT NULL,
                step VARCHAR(32) NOT NULL,
                status VARCHAR(32) NOT NULL,
                error_step VARCHAR(32),
                error_msg TEXT,
                retry_count INT NOT NULL DEFAULT 0,
                create_time TIMESTAMP NOT NULL DEFAULT now(),
                update_time TIMESTAMP NOT NULL DEFAULT now()
            );
            CREATE INDEX IF NOT EXISTS idx_%1$s_pipeline_tenant
                ON %1$s.document_pipeline_state (tenant_id);
            CREATE INDEX IF NOT EXISTS idx_%1$s_pipeline_status
                ON %1$s.document_pipeline_state (status);
            ALTER TABLE %1$s.document_pipeline_state ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.document_pipeline_state FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_pipeline ON %1$s.document_pipeline_state;
            CREATE POLICY tenant_isolation_pipeline ON %1$s.document_pipeline_state
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.document_pipeline_state TO company_rag_app;
            """;

    /** tool_approval_request 的建表 + 8 列补齐 + 4 索引 + RLS + 授权 DDL（{@code %1$s} 为 schema 名）。 */
    private static final String TOOL_APPROVAL_DDL = """
            CREATE TABLE IF NOT EXISTS %1$s.tool_approval_request (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                tool_name VARCHAR(64) NOT NULL,
                args_json TEXT,
                session_id VARCHAR(128),
                requester_user_id BIGINT,
                status VARCHAR(16) NOT NULL,
                result TEXT,
                requested_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                decided_at TIMESTAMP
            );
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS tool_call_id VARCHAR(128);
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS thread_id VARCHAR(64);
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS approval_mode VARCHAR(16);
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_state VARCHAR(16);
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_attempts INT DEFAULT 0;
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_epoch INT DEFAULT 0;
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_started_at TIMESTAMP WITH TIME ZONE;
            ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS query_text TEXT;
            CREATE INDEX IF NOT EXISTS idx_%1$s_tool_approval_status
                ON %1$s.tool_approval_request (tenant_id, status);
            CREATE INDEX IF NOT EXISTS idx_%1$s_tool_approval_time
                ON %1$s.tool_approval_request (tenant_id, requested_at DESC);
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_tool_approval_toolcall
                ON %1$s.tool_approval_request (tenant_id, tool_call_id);
            CREATE INDEX IF NOT EXISTS idx_%1$s_tool_approval_thread
                ON %1$s.tool_approval_request (tenant_id, thread_id);
            ALTER TABLE %1$s.tool_approval_request ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.tool_approval_request FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_tool_approval ON %1$s.tool_approval_request;
            CREATE POLICY tenant_isolation_tool_approval ON %1$s.tool_approval_request
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.tool_approval_request TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.tool_approval_request_id_seq TO company_rag_app;
            """;
}
