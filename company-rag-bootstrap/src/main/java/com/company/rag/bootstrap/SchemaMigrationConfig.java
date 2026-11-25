package com.company.rag.bootstrap;

import com.company.rag.common.constant.EvalRegressionReportDdl;
import com.company.rag.common.constant.WorkflowDdl;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * 数据库 Schema 迁移配置
 * 
 * 用于在应用启动时自动执行必要的表结构变更（如添加新列）
 * 本项目未启用 Flyway，本类是存量环境表结构变更的启动兜底通道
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
            
            try {
                // 1. 查询所有租户 schema
                List<String> tenantSchemas = jdbcTemplate.queryForList(
                        "SELECT schema_name FROM information_schema.schemata " +
                        "WHERE schema_name LIKE 'tenant_%'",
                        String.class
                );
                
                log.info("发现 {} 个租户 schema: {}", tenantSchemas.size(), tenantSchemas);
                
                int migratedCount = 0;
                int skippedCount = 0;
                
                // 2. 遍历每个租户 schema，检查并添加 feedback 列
                for (String schemaName : tenantSchemas) {
                    try {
                        // 检查列是否已存在
                        Boolean columnExists = jdbcTemplate.queryForObject(
                                "SELECT EXISTS (" +
                                "  SELECT 1 FROM information_schema.columns " +
                                "  WHERE table_schema = ? AND table_name = 'rag_session' AND column_name = 'feedback'" +
                                ")",
                                Boolean.class,
                                schemaName
                        );
                        
                        if (columnExists != null && columnExists) {
                            log.debug("Schema [{}] 的 rag_session 表已存在 feedback 列，跳过", schemaName);
                            skippedCount++;
                        } else {
                            // 添加 feedback 列（NOT NULL + DEFAULT 0，避免影响现有数据）
                            String alterSql = String.format(
                                    "ALTER TABLE %s.rag_session ADD COLUMN feedback SMALLINT NOT NULL DEFAULT 0",
                                    schemaName
                            );
                            jdbcTemplate.execute(alterSql);

                            log.info("Schema [{}] 的 rag_session 表成功添加 feedback 列", schemaName);
                            migratedCount++;
                        }

                        // 索引位于 if/else 之后、两分支共用：存量 schema（列已存在）重跑时
                        // 同样要建上 feedback 索引，不能因列已存在而跳过（否则该索引永远建不上）
                        String createIndexSql = String.format(
                                "CREATE INDEX IF NOT EXISTS idx_%s_session_feedback ON %s.rag_session(feedback)",
                                schemaName, schemaName
                        );
                        jdbcTemplate.execute(createIndexSql);

                    } catch (Exception e) {
                        if (isOwnerPrivilegeError(e)) {
                            // CREATE INDEX 无属主权限属预期噪音（索引已存在时重放），降级为 warn
                            log.warn("Schema [{}] 的 feedback 列迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}",
                                    schemaName, e.getMessage());
                        } else {
                            log.error("Schema [{}] 的 feedback 列迁移失败：{}", schemaName, e.getMessage());
                        }
                        // 继续处理下一个 schema，不中断整体迁移
                    }
                }
                
                log.info("rag_session 表 feedback 列迁移完成：成功 {} 个，跳过 {} 个", migratedCount, skippedCount);
                
            } catch (Exception e) {
                log.error("rag_session 表 feedback 列迁移失败：{}", e.getMessage(), e);
                // 不抛出异常，避免启动失败（已有数据不影响核心功能）
            }
        };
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

            try {
                List<String> tenantSchemas = jdbcTemplate.queryForList(
                        "SELECT schema_name FROM information_schema.schemata " +
                        "WHERE schema_name LIKE 'tenant_%'",
                        String.class
                );

                int migratedCount = 0;
                int skippedCount = 0;

                for (String schemaName : tenantSchemas) {
                    try {
                        // 检查 user_id 是否已是 NOT NULL
                        Boolean isNotNull = jdbcTemplate.queryForObject(
                                "SELECT is_nullable = 'NO' FROM information_schema.columns " +
                                "WHERE table_schema = ? AND table_name = 'rag_session' AND column_name = 'user_id'",
                                Boolean.class,
                                schemaName
                        );

                        if (Boolean.TRUE.equals(isNotNull)) {
                            log.debug("Schema [{}] 的 rag_session.user_id 已是 NOT NULL，跳过", schemaName);
                            skippedCount++;
                            continue;
                        }

                        // 回填历史 NULL 行（与代码兜底逻辑一致，使用用户 1）
                        String backfillSql = String.format(
                                "UPDATE %s.rag_session SET user_id = 1 WHERE user_id IS NULL",
                                schemaName
                        );
                        jdbcTemplate.execute(backfillSql);

                        // 收紧为 NOT NULL
                        String alterSql = String.format(
                                "ALTER TABLE %s.rag_session ALTER COLUMN user_id SET NOT NULL",
                                schemaName
                        );
                        jdbcTemplate.execute(alterSql);

                        log.info("Schema [{}] 的 rag_session.user_id 已收紧为 NOT NULL", schemaName);
                        migratedCount++;

                    } catch (Exception e) {
                        if (isOwnerPrivilegeError(e)) {
                            // 无表属主权限时 ALTER 必然失败，属预期噪音（列已由 superuser 建好），降级为 warn
                            log.warn("Schema [{}] 的 user_id NOT NULL 迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}",
                                    schemaName, e.getMessage());
                        } else {
                            log.error("Schema [{}] 的 user_id NOT NULL 迁移失败：{}", schemaName, e.getMessage());
                        }
                        // 继续处理下一个 schema，不中断整体迁移
                    }
                }

                log.info("rag_session.user_id NOT NULL 迁移完成：成功 {} 个，跳过 {} 个", migratedCount, skippedCount);

            } catch (Exception e) {
                log.error("rag_session.user_id NOT NULL 迁移失败：{}", e.getMessage(), e);
                // 不抛出异常，避免启动失败
            }
        };
    }

    /**
     * 为所有租户 schema 幂等创建 answer_eval_result 表、索引并启用 RLS
     * （与 rag_session 一致：tenant_id = current_tenant_id()）。
     */
    @Bean
    public ApplicationRunner migrateAnswerEvalResultTable() {
        return args -> {
            log.info("开始执行 answer_eval_result 表迁移...");
            try {
                List<String> tenantSchemas = jdbcTemplate.queryForList(
                        "SELECT schema_name FROM information_schema.schemata " +
                        "WHERE schema_name LIKE 'tenant_%'",
                        String.class
                );
                int migratedCount = 0;
                for (String schemaName : tenantSchemas) {
                    // schemaName 白名单校验，防 SQL 注入
                    if (!schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
                        log.warn("跳过非法 schema 名：{}", schemaName);
                        continue;
                    }
                    String ddl = """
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
                        """.formatted(schemaName);
                    jdbcTemplate.execute(ddl);
                    migratedCount++;
                }
                log.info("answer_eval_result 表迁移完成：处理 {} 个 schema", migratedCount);
            } catch (Exception e) {
                // 不抛出异常，避免启动失败
                if (isOwnerPrivilegeError(e)) {
                    log.warn("answer_eval_result 表迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}", e.getMessage());
                } else {
                    log.error("answer_eval_result 表迁移失败：{}", e.getMessage(), e);
                }
            }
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
     *       缺失即抛异常终止启动——本 runner 属阻断性迁移，<b>不适用</b> {@link #isOwnerPrivilegeError}
     *       的 warn 降级（降级会导致列没加上却启动成功，首次 GRAPH 落单才炸）。</li>
     * </ol>
     */
    @Bean
    public ApplicationRunner migrateToolApprovalTable() {
        return args -> {
            log.info("开始执行 tool_approval_request 表迁移...");
            List<String> failedSchemas = new java.util.ArrayList<>();
            int migratedCount = 0;
            try {
                List<String> tenantSchemas = jdbcTemplate.queryForList(
                        "SELECT schema_name FROM information_schema.schemata " +
                        "WHERE schema_name LIKE 'tenant_%'",
                        String.class
                );
                for (String schemaName : tenantSchemas) {
                    // schemaName 白名单校验，防 SQL 注入
                    if (schemaName == null || !schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
                        log.warn("跳过非法 schema 名：{}", schemaName);
                        continue;
                    }
                    try {
                        for (String statement : toolApprovalMigrationStatements(schemaName)) {
                            jdbcTemplate.execute(statement);
                        }
                        assertToolApprovalColumnsPresent(schemaName);
                        migratedCount++;
                    } catch (Exception e) {
                        // 单个租户失败不中断其余租户；循环结束后统一 fail-fast
                        log.error("Schema [{}] 的 tool_approval_request 迁移失败：{}", schemaName, e.getMessage(), e);
                        failedSchemas.add(schemaName);
                    }
                }
                log.info("tool_approval_request 表迁移完成：成功 {} 个，失败 {} 个",
                        migratedCount, failedSchemas.size());
            } catch (Exception e) {
                log.error("tool_approval_request 表迁移失败：{}", e.getMessage(), e);
                throw new IllegalStateException("tool_approval_request 表迁移失败", e);
            }
            if (!failedSchemas.isEmpty()) {
                // 审批门属阻断功能：缺列会让首次 GRAPH 落单直接失败，必须让启动失败而非带病运行
                throw new IllegalStateException(
                        "tool_approval_request 表迁移存在失败 schema：" + failedSchemas);
            }
        };
    }

    /** 审批表迁移新增的 8 列（与 tenant 模块 buildCreateTableSql 的同名 ALTER 保持同一份列集合）。 */
    private static final List<String> TOOL_APPROVAL_NEW_COLUMNS = List.of(
            "tool_call_id", "thread_id", "approval_mode",
            "resume_state", "resume_attempts", "resume_epoch", "resume_started_at", "query_text");

    /**
     * 组装单个 schema 的 tool_approval_request 迁移语句列表（逐条执行，失败可定位）。
     * 用 {@code %1$s} 单实参复用，与既有风格一致。
     */
    private List<String> toolApprovalMigrationStatements(String schemaName) {
        String ddl = """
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
            """.formatted(schemaName);
        return java.util.Arrays.stream(ddl.split(";"))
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
                String.class,
                schemaName
        );
        List<String> missing = TOOL_APPROVAL_NEW_COLUMNS.stream()
                .filter(c -> !actual.contains(c))
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "Schema [" + schemaName + "] 的 tool_approval_request 缺少列：" + missing);
        }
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
            try {
                List<String> tenantSchemas = jdbcTemplate.queryForList(
                        "SELECT schema_name FROM information_schema.schemata " +
                        "WHERE schema_name LIKE 'tenant_%'",
                        String.class
                );
                int migratedCount = 0;
                for (String schemaName : tenantSchemas) {
                    // schemaName 白名单校验，防 SQL 注入
                    if (!schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
                        log.warn("跳过非法 schema 名：{}", schemaName);
                        continue;
                    }
                    String ddl = """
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
                        """.formatted(schemaName);
                    jdbcTemplate.execute(ddl);
                    migratedCount++;
                }
                log.info("document_pipeline_state 表迁移完成：处理 {} 个 schema", migratedCount);
            } catch (Exception e) {
                // 不抛出异常，避免启动失败
                if (isOwnerPrivilegeError(e)) {
                    log.warn("document_pipeline_state 表迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}", e.getMessage());
                } else {
                    log.error("document_pipeline_state 表迁移失败：{}", e.getMessage(), e);
                }
            }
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
            int[] processed = {0};
            forAllTenantSchemas(schemaName -> {
                try {
                    jdbcTemplate.execute(EvalRegressionReportDdl.build(schemaName));
                    processed[0]++;
                } catch (Exception e) {
                    // 权限缺失（表已由 superuser 建好、应用身份无权重放 DDL）为预期噪音，降级为 warn
                    if (isOwnerPrivilegeError(e)) {
                        log.warn("Schema [{}] 的 eval_regression_report 表迁移跳过（无表属主 DDL 权限，结构已由迁移/部署方建好）：{}",
                                schemaName, e.getMessage());
                    } else {
                        // 真正建表失败的可见性需保留，继续处理下一个 schema，不中断整体迁移
                        log.error("Schema [{}] 的 eval_regression_report 表迁移失败：{}", schemaName, e.getMessage());
                    }
                }
            });
            log.info("eval_regression_report 表迁移完成：处理 {} 个 schema", processed[0]);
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
            int[] processed = {0};
            forAllTenantSchemas(schemaName -> {
                try {
                    // 两条语句对已置位的表都是 no-op，可重复执行；
                    // NO FORCE 与 V1 迁移保持一致，消除残留 force 标志的状态歧义
                    jdbcTemplate.execute("ALTER TABLE " + schemaName
                            + ".vector_store DISABLE ROW LEVEL SECURITY");
                    jdbcTemplate.execute("ALTER TABLE " + schemaName
                            + ".vector_store NO FORCE ROW LEVEL SECURITY");
                    processed[0]++;
                } catch (Exception e) {
                    if (isOwnerPrivilegeError(e)) {
                        // 无表属主权限时 ALTER ... RLS 必然失败，属预期噪音，降级为 warn
                        log.warn("Schema [{}] 的 vector_store 关闭 RLS 跳过（无表属主权限，RLS 状态已由迁移/部署方处理）：{}",
                                schemaName, e.getMessage());
                    } else {
                        // 继续处理下一个 schema，不中断整体迁移
                        log.error("Schema [{}] 的 vector_store 关闭 RLS 失败：{}", schemaName, e.getMessage());
                    }
                }
            });
            log.info("vector_store 关闭 RLS 迁移完成：处理 {} 个 schema", processed[0]);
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
            int[] processed = {0};
            forAllTenantSchemas(schemaName -> {
                try {
                    jdbcTemplate.execute(WorkflowDdl.build(schemaName));
                    processed[0]++;
                } catch (Exception e) {
                    if (isOwnerPrivilegeError(e)) {
                        log.warn("Schema [{}] 的 workflow 表迁移跳过（无表属主 DDL 权限，需 DBA 以 superuser 执行 V6）：{}",
                                schemaName, e.getMessage());
                    } else {
                        // 建表失败的可见性必须保留：缺表会让该租户点审批直接报错
                        log.error("Schema [{}] 的 workflow 表迁移失败：{}", schemaName, e.getMessage());
                    }
                }
            });
            log.info("workflow 表迁移完成：处理 {} 个 schema", processed[0]);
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
            int[] processed = {0};
            forAllTenantSchemas(schemaName -> {
                try {
                    // UPDATE 是 DML 不是 DDL，company_rag_app 有权限，生产也能真正生效
                    int updated = jdbcTemplate.update("UPDATE " + schemaName
                            + ".rag_document SET publish_status = 'PUBLISHED' "
                            + "WHERE status = 2 AND publish_status = 'NONE'");
                    if (updated > 0) {
                        log.info("Schema [{}] 回填 publish_status=PUBLISHED 共 {} 行", schemaName, updated);
                    }
                    processed[0]++;
                } catch (Exception e) {
                    // 缺列（V5 未执行）或缺表属环境问题，记录后继续下一个 schema，不中断启动
                    log.warn("Schema [{}] 的 publish_status 回填跳过：{}", schemaName, e.getMessage());
                }
            });
            log.info("rag_document.publish_status 回填完成：处理 {} 个 schema", processed[0]);
        };
    }

    /**
     * 判断 DDL 失败是否因「当前角色无表属主权限」所致。
     *
     * <p>在 production 以 company_rag_app（非 superuser、非属主）身份启动时，这些启动期
     * 兜底建表 runner 会对已由迁移/部署方用 superuser 建好的表重复执行 ALTER/CREATE POLICY/
     * GRANT 等 DDL，必然因 must be owner 失败。此时报错是「预期噪音」而非故障：表已就绪、
     * GRANT 与 RLS 策略齐全，应用读写不受影响。将其降为 warn 可避免每次启动刷 8+条误导性 error，
     * 同时保留对真正建表失败（非权限类）的 error 可见性。
     */
    private boolean isOwnerPrivilegeError(Exception e) {
        if (e == null) {
            return false;
        }
        // 逐层剥离 Spring 包装（UncategorizedSQLException → 原 PostgreSQLException 链）
        Throwable cause = e;
        while (cause != null) {
            String msg = cause.getMessage();
            if (msg != null && (msg.contains("must be owner of table")
                    || msg.contains("must be owner of schema")
                    || msg.contains("permission denied"))) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 遍历所有租户 schema，对每个合法 schema 执行指定操作。
     *
     * <p>统一收敛「查询 tenant_% schema + 正则白名单校验收 + per-schema 防御」样板，
     * 供新增迁移 runner 复用。回调内抛出的异常由调用方（runner）自行 try/catch 决定是否中断。
     */
    private void forAllTenantSchemas(java.util.function.Consumer<String> action) {
        List<String> tenantSchemas = jdbcTemplate.queryForList(
                "SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%'",
                String.class
        );
        for (String schemaName : tenantSchemas) {
            // schemaName 白名单校验，防 SQL 注入
            if (schemaName == null || !schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
                log.warn("跳过非法 schema 名：{}", schemaName);
                continue;
            }
            action.accept(schemaName);
        }
    }
}
