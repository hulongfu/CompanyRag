package com.company.rag.workflow.integration;

import com.company.rag.common.constant.WorkflowDdl;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link WorkflowDdl} 真 PG 落地验证（Testcontainers + 纯 JDBC，不加载 Spring 上下文）。
 *
 * <p>装配范式对齐同目录 {@code WorkflowInfraIntegrationTest}：本模块没有
 * {@code @SpringBootConfiguration}，且本类只验证 DDL 与 RLS，Spring 上下文纯属多余依赖。</p>
 *
 * <p><b>为什么打 {@code @Tag("integration-test")} 而不是 {@code @IntegrationTest}</b>：
 * 该组合注解含 {@code @SpringBootTest}，在本模块运行会直接
 * {@code Unable to find a @SpringBootConfiguration}（上下文加载失败＝一个永远跑不起来的假 IT）。
 * 这里只取其中真正需要的语义——与 {@code @IntegrationTest} 同一个 tag，默认被根 pom 的
 * {@code excludedGroups=integration-test} 排除，本地用
 * {@code -Dgroups=integration-test -DexcludedGroups=none -Dtest=WorkflowDefinitionDdlIT} 手动跑。</p>
 *
 * <p>覆盖：① DDL 落地（定义表 / graph_id 唯一索引 / origin 补列）；② RLS 行为隔离（以
 * {@code company_rag_app} 身份）；③ 同一份 DDL 重复执行幂等；④ 存量旧结构表被
 * {@code ADD COLUMN IF NOT EXISTS} 补齐 origin 两列。</p>
 */
@Tag("integration-test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WorkflowDefinitionDdlIT {

    /** 主验证 schema（WorkflowDdl.build 的入参，同时用于拼索引名 idx_&lt;schema&gt;_wf_def_graph_id） */
    private static final String SCHEMA = "tenant_it1";
    /** 专供「存量表补列」用例的 schema：先建不含 origin 两列的旧结构，再跑新 DDL */
    private static final String LEGACY_SCHEMA = "tenant_it_legacy";
    /** WorkflowDdl 三条 policy 的 TO 子句角色名（WorkflowDdl.java:84/88/99），必须逐字一致 */
    private static final String APP_ROLE = "company_rag_app";
    private static final String APP_PASSWORD = "***";

    /**
     * policy 表达式依赖的辅助函数，取自 sql/init.sql:335（生产由 init.sql 建在 public）。
     * 不先建它，{@code CREATE POLICY ... current_tenant_id()} 会直接 function does not exist。
     */
    private static final String CURRENT_TENANT_ID_FN = """
            CREATE OR REPLACE FUNCTION public.current_tenant_id() RETURNS BIGINT AS $$
            BEGIN
                RETURN COALESCE(current_setting('app.tenant_id', true)::BIGINT, 0);
            END;
            $$ LANGUAGE plpgsql STABLE
            """;

    static PostgreSQLContainer<?> pg;
    /** superuser（Testcontainers 默认 postgres）：负责建 schema / 角色 / 执行 DDL */
    static HikariDataSource superDs;
    /** 非特权应用身份：RLS 行为验证必须用它（superuser 恒定绕过 RLS） */
    static HikariDataSource appDs;

    @BeforeAll
    static void setUp() {
        pg = new PostgreSQLContainer<>("postgres:16-alpine");
        pg.start();

        superDs = dataSource(pg.getUsername(), pg.getPassword());

        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
            st.execute("CREATE SCHEMA IF NOT EXISTS " + LEGACY_SCHEMA);
            st.execute(CURRENT_TENANT_ID_FN);
            // Testcontainers 的默认连接是 superuser，而 PG 对 superuser / BYPASSRLS 角色
            // 无条件跳过 RLS（即使 FORCE ROW LEVEL SECURITY）。要做「行为」验证，只能另建
            // 与 policy TO 子句同名的非特权角色——名字必须逐字对齐 WorkflowDdl。
            st.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + APP_ROLE + "') THEN "
                    + "CREATE ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; ELSE "
                    + "ALTER ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; END IF; END $$;");
            st.execute("GRANT CONNECT ON DATABASE " + pg.getDatabaseName() + " TO " + APP_ROLE);
            st.execute("GRANT USAGE ON SCHEMA public TO " + APP_ROLE);
        } catch (SQLException e) {
            throw new IllegalStateException("IT 前置（schema/函数/角色）准备失败", e);
        }

        applyDdl(SCHEMA);
        // WorkflowDdl 只授表/序列权限，schema USAGE 由 TenantServiceImpl.createTenantSchema 负责
        // （TenantServiceImpl.java:161），IT 里同样要补上，否则应用身份连表都进不去。
        grantSchemaUsage(SCHEMA);
        grantSchemaUsage(LEGACY_SCHEMA);

        appDs = dataSource(APP_ROLE, APP_PASSWORD);
    }

    @AfterAll
    static void tearDown() {
        if (appDs != null) {
            appDs.close();
        }
        if (superDs != null) {
            superDs.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    static HikariDataSource dataSource(String user, String password) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(pg.getJdbcUrl());
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(4);
        return new HikariDataSource(cfg);
    }

    static void applyDdl(String schema) {
        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(WorkflowDdl.build(schema));
        } catch (SQLException e) {
            throw new AssertionError("WorkflowDdl.build(\"" + schema + "\") 执行失败", e);
        }
    }

    static void grantSchemaUsage(String schema) {
        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + APP_ROLE);
        } catch (SQLException e) {
            throw new IllegalStateException("schema USAGE 授权失败：" + schema, e);
        }
    }

    // ---------- 查询小工具（全部走 information_schema / pg_catalog，不依赖任何 ORM） ----------

    static boolean columnExists(String schema, String table, String column) throws SQLException {
        return exists("SELECT 1 FROM information_schema.columns WHERE table_schema = ? "
                + "AND table_name = ? AND column_name = ?", schema, table, column);
    }

    static boolean tableExists(String schema, String table) throws SQLException {
        return exists("SELECT 1 FROM information_schema.tables WHERE table_schema = ? AND table_name = ?",
                schema, table);
    }

    private static boolean exists(String sql, String... params) throws SQLException {
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static List<String> indexDefs(String schema, String table) throws SQLException {
        List<String> defs = new ArrayList<>();
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND tablename = ?")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    defs.add(rs.getString(1));
                }
            }
        }
        return defs;
    }

    static long countIndexes(String schema) throws SQLException {
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM pg_indexes WHERE schemaname = ?")) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /**
     * ① DDL 落地：定义表存在、graph_id 上有唯一索引、workflow_instance 补齐 origin 列。
     * 这三样是「Agent 可选工作流」能否跑起来的地基：缺表→接口 500，缺唯一索引→并发重复 graphId，
     * 缺 origin 列→审批完成后回不到发起人会话。
     */
    @Test
    @Order(1)
    void ddlLandsDefinitionTableUniqueIndexAndOriginColumns() throws Exception {
        applyDdl(SCHEMA);

        assertTrue(tableExists(SCHEMA, "workflow_definition"),
                "workflow_definition 未落地：定义接口会直接 relation does not exist");
        assertTrue(tableExists(SCHEMA, "workflow_instance"), "workflow_instance 未落地");
        assertTrue(tableExists(SCHEMA, "workflow_approval_task"), "workflow_approval_task 未落地");
        // checkpoint 表名必须查小写：WorkflowDdl 与 graph-core PostgresSaver 的 CREATE TABLE 都<b>没加双引号</b>，
        // PostgreSQL 会把未加引号的标识符统一折叠成小写，所以 GraphThread 实际落地为 graphthread。
        // 若在此按 "GraphThread" 查 information_schema，表存在也永远查不到（假阴性）。
        assertTrue(tableExists(SCHEMA, "graphthread") && tableExists(SCHEMA, "graphcheckpoint"),
                "🔴 checkpoint 表未预建：应用身份对租户 schema 无 CREATE 权限，saver 自建必然 42501");

        assertTrue(columnExists(SCHEMA, "workflow_instance", "origin_session_id"),
                "origin_session_id 缺列：实体映射到 insert 即 42703，审批完成也回不到发起人会话");
        assertTrue(columnExists(SCHEMA, "workflow_instance", "origin_user_id"), "origin_user_id 缺列");

        List<String> defs = indexDefs(SCHEMA, "workflow_definition");
        assertTrue(defs.stream().anyMatch(d -> d.toUpperCase().contains("UNIQUE") && d.contains("graph_id")),
                "graph_id 上必须存在唯一索引（租户内 graphId 唯一 = 工具名唯一的前提），实际：" + defs);
    }

    /**
     * ② RLS <b>行为</b>验证（非「policy 落地」验证）。
     *
     * <p>采用行为验证而非只查 {@code pg_policies} 的原因：Testcontainers 默认连接虽是 superuser
     * （会绕过 RLS），但 policy 的 {@code TO} 子句角色名在 {@link WorkflowDdl} 里是硬编码的
     * {@code company_rag_app}，建同名 LOGIN 角色 + GRANT CONNECT/USAGE 的成本只有几条语句，
     * 完全可行——因此没有必要退化成「policy 对象存在」这种证明不了隔离的弱断言。</p>
     *
     * <p>断言链：以 {@code app.tenant_id=1} 插入 → 租户 1 可见 1 行 → 同连接切 {@code app.tenant_id=2}
     * → 0 行（USING 过滤生效）→ 再以租户 2 身份插 {@code tenant_id=1} 的行必须被 WITH CHECK 拒绝。</p>
     */
    @Test
    @Order(2)
    void rlsIsolatesWorkflowDefinitionRowsAcrossTenants() throws Exception {
        applyDdl(SCHEMA);
        String graphId = "it-rls-" + System.nanoTime();

        try (Connection app = appDs.getConnection()) {
            try (Statement st = app.createStatement()) {
                st.execute("SET search_path TO " + SCHEMA + ", public");
                st.execute("SET app.tenant_id = 1");
                st.executeUpdate("INSERT INTO workflow_definition "
                        + "(tenant_id, graph_id, name, description, input_schema, spec_json, status) VALUES "
                        + "(1, '" + graphId + "', 'rls-a', 'd', '{}', '{\"nodes\":[],\"edges\":[]}', 'ENABLED')");
            }
            assertEquals(1, countAs(app, graphId), "租户 1 必须能读到自己刚插入的定义");

            // 同一连接切租户：与生产 TenantSchemaInterceptor「每条 SQL 前重设」的语义等价
            try (Statement st = app.createStatement()) {
                st.execute("SET app.tenant_id = 2");
            }
            assertEquals(0, countAs(app, graphId),
                    "🔴 红线：切到 app.tenant_id=2 后仍能看到租户 1 的定义，说明 USING 子句没生效");

            try (Statement st = app.createStatement()) {
                SQLException denied = assertThrows(SQLException.class,
                        () -> st.executeUpdate("INSERT INTO workflow_definition "
                                + "(tenant_id, graph_id, name, description, input_schema, spec_json, status) VALUES "
                                + "(1, '" + graphId + "-cross', 'x', 'd', '{}', '{}', 'ENABLED')"),
                        "🔴 租户 2 以 tenant_id=1 插入必须被 WITH CHECK 拒绝");
                assertTrue(denied.getMessage() != null
                                && (denied.getMessage().contains("row-level security")
                                || denied.getMessage().contains("policy")),
                        "错误信息应指向 RLS policy，实际：" + denied.getMessage());
            }
        } finally {
            cleanupDefinitions(graphId);
        }
    }

    static long countAs(Connection app, String graphId) throws SQLException {
        try (Statement st = app.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM workflow_definition WHERE graph_id = '"
                     + graphId + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static void cleanupDefinitions(String graphIdPrefix) {
        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM " + SCHEMA + ".workflow_definition WHERE graph_id LIKE '"
                    + graphIdPrefix + "%'");
        } catch (SQLException e) {
            // 清理失败不影响断言结论，留给容器销毁兜底
        }
    }

    /**
     * ③ 幂等：同一份 DDL 重复执行必须无异常。
     * 启动兜底 runner（{@code SchemaMigrationConfig.migrateWorkflowTables}）每次启动都会对每个租户
     * schema 重放一次，不幂等 = 第二次启动直接起不来。
     */
    @Test
    @Order(3)
    void ddlIsIdempotentOnSecondRun() throws Exception {
        long before = countIndexes(SCHEMA);

        assertDoesNotThrow(() -> applyDdl(SCHEMA), "第二次执行同一份 DDL 不应抛异常");
        assertDoesNotThrow(() -> applyDdl(SCHEMA), "第三次执行同一份 DDL 不应抛异常");

        assertEquals(before, countIndexes(SCHEMA), "重复执行不得新增/丢失索引（IF NOT EXISTS 未覆盖全部对象）");
        assertTrue(tableExists(SCHEMA, "workflow_definition"), "重复执行后定义表仍在");
    }

    /**
     * ④ 存量租户补列：先建<b>不含</b> origin 两列的旧结构 {@code workflow_instance}，
     * 再跑新 DDL，断言两列已被 {@code ADD COLUMN IF NOT EXISTS} 补齐。
     *
     * <p>这是存量租户的真实路径：老库里 workflow_instance 早已存在，{@code CREATE TABLE IF NOT EXISTS}
     * 不会动它，新列只能靠那两条 ALTER。若它们缺失，存量租户升级后第一次 start 就 42703。</p>
     */
    @Test
    @Order(4)
    void ddlBackfillsOriginColumnsOnExistingLegacyTable() throws Exception {
        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + LEGACY_SCHEMA + ".workflow_instance ("
                    + "id BIGSERIAL PRIMARY KEY, tenant_id BIGINT NOT NULL, graph_id VARCHAR(128) NOT NULL, "
                    + "status VARCHAR(32) NOT NULL, current_node VARCHAR(128), interrupted_at VARCHAR(128), "
                    + "thread_id VARCHAR(256) NOT NULL, created_by VARCHAR(64), "
                    + "created_at TIMESTAMP DEFAULT now(), updated_at TIMESTAMP DEFAULT now())");
        }
        assertFalse(columnExists(LEGACY_SCHEMA, "workflow_instance", "origin_session_id"),
                "前置条件被破坏：旧结构本不该含 origin 列");
        assertFalse(columnExists(LEGACY_SCHEMA, "workflow_instance", "origin_user_id"),
                "前置条件被破坏：旧结构本不该含 origin 列");

        applyDdl(LEGACY_SCHEMA);

        assertTrue(columnExists(LEGACY_SCHEMA, "workflow_instance", "origin_session_id"),
                "ADD COLUMN IF NOT EXISTS 未对存量表补 origin_session_id");
        assertTrue(columnExists(LEGACY_SCHEMA, "workflow_instance", "origin_user_id"),
                "ADD COLUMN IF NOT EXISTS 未对存量表补 origin_user_id");
    }
}
