package com.company.rag.workflow.integration;

import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.db.TenantAwareDataSource;
import com.company.rag.workflow.engine.TenantAwarePostgresSaver;
import com.company.rag.workflow.engine.WorkflowStateSerializer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * checkpoint 建表幂等性与索引唯一性的真 PG 验证（runbook 6.1 第 12 条）。
 *
 * <p><b>被验的缺陷</b>：框架 {@code PostgresSaver.initTable} 的 create 批次里三条索引写成
 * {@code CREATE INDEX idx_lg4jcheckpoint_thread_id ...}——没有 {@code IF NOT EXISTS}，
 * 索引名也没有 schema 前缀。于是：
 * <ol>
 *   <li>与 {@code WorkflowDdl} 的前缀索引互不冲突，同一张表叠出两套索引（每次写双份维护）；</li>
 *   <li>{@code ensuredTenants} 只在单进程内去重，进程重启后再执行一次就必抛
 *       {@code relation "idx_lg4jcheckpoint_thread_id" already exists}。</li>
 * </ol>
 *
 * <p>因此本类固化两件事：索引只有一套且全部带 schema 前缀；换一个新 saver 实例再建一次
 * （等价于进程重启后 {@code ensuredTenants} 清空）不抛异常且索引数量不变。</p>
 *
 * <p>装配范式对齐同目录 {@code WorkflowInfraIntegrationIT}：纯 JDBC + Testcontainers，
 * 不加载 Spring 上下文（本模块无 {@code @SpringBootConfiguration}）。与它一样打
 * {@code @Tag("integration-test")}，默认被根 pom 的 {@code excludedGroups=integration-test} 排除，
 * 本地用 {@code -Dgroups=integration-test -DexcludedGroups=none} 手动跑。</p>
 */
@Tag("integration-test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CheckpointIndexIdempotencyIT {

    private static final String SCHEMA = "tenant_cp";
    private static final long TENANT_ID = 1L;

    /** 框架 PostgresSaver 内置 DDL 的索引名（无前缀），出现即说明框架那份 DDL 又被执行了 */
    private static final List<String> FRAMEWORK_INDEX_NAMES = List.of(
            "idx_lg4jcheckpoint_thread_id",
            "idx_lg4jcheckpoint_thread_id_saved_at_desc",
            "idx_unique_lg4jthread_thread_name_unreleased");

    static PostgreSQLContainer<?> pg;
    static HikariDataSource hikari;

    @BeforeAll
    static void setUp() {
        pg = new PostgreSQLContainer<>("postgres:16-alpine");
        pg.start();

        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(pg.getJdbcUrl());
        cfg.setUsername(pg.getUsername());
        cfg.setPassword(pg.getPassword());
        cfg.setMaximumPoolSize(4);
        hikari = new HikariDataSource(cfg);

        try (Connection c = hikari.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        } catch (SQLException e) {
            throw new IllegalStateException("IT 前置 schema 准备失败", e);
        }
    }

    @AfterAll
    static void tearDown() {
        if (hikari != null) {
            hikari.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    @AfterEach
    void clearCtx() {
        TenantContext.clear();
    }

    /**
     * 索引只有一套且全部带 schema 前缀：框架那份无前缀索引一条都不允许出现。
     * 出现即说明 saver 又走了框架内置 DDL，双套索引写放大回归。
     */
    @Test
    @Order(1)
    void ensureTables_createsOnlyPrefixedIndexes() throws Exception {
        withTenant(() -> {
            newSaver().ensureTablesForCurrentTenant(false);
            return null;
        });

        for (String frameworkName : FRAMEWORK_INDEX_NAMES) {
            assertEquals(0, countIndexByName(frameworkName),
                    "出现框架的无前缀索引 " + frameworkName + "：说明执行的是框架内置 DDL，"
                            + "会与项目前缀索引叠成两套");
        }
        assertEquals(1, countIndexByName("idx_" + SCHEMA + "_lg4jcheckpoint_thread_id"));
        assertEquals(1, countIndexByName("idx_" + SCHEMA + "_lg4jcheckpoint_thread_id_saved_at_desc"));
        assertEquals(1, countIndexByName("idx_" + SCHEMA + "_unique_lg4jthread_thread_name_unreleased"));
    }

    /**
     * 重启等价重放不抛异常：新建一个 saver 实例（ensuredTenants 为空，等价于进程重启）再建一次表。
     * 修复前这里必抛 relation "idx_lg4jcheckpoint_thread_id" already exists。
     */
    @Test
    @Order(2)
    void ensureTables_survivesProcessRestartReplay() throws Exception {
        long indexesBefore = countCheckpointIndexes();

        assertDoesNotThrow(() -> withTenant(() -> {
            newSaver().ensureTablesForCurrentTenant(false);
            return null;
        }), "进程重启后重放建表不应抛异常（框架索引缺 IF NOT EXISTS 时会抛 already exists）");

        assertEquals(indexesBefore, countCheckpointIndexes(),
                "重放建表后索引数量发生变化：说明又建出了一套索引");
    }

    /** 三次重放（模拟连续重启或多实例并发启动）后结构仍然只有一套。 */
    @Test
    @Order(3)
    void ensureTables_repeatedReplayKeepsSingleIndexSet() throws Exception {
        for (int i = 0; i < 3; i++) {
            withTenant(() -> {
                newSaver().ensureTablesForCurrentTenant(false);
                return null;
            });
        }
        // GraphCheckpoint: 主键 + 2 条项目索引 = 3；GraphThread: 主键 + 1 条部分唯一 = 2
        assertEquals(3, countIndexesOn("graphcheckpoint"));
        assertEquals(2, countIndexesOn("graphthread"));
    }

    // ---------- 装配与查询工具 ----------

    /** 每次调用都产出一个全新 saver，用于模拟「进程重启后 ensuredTenants 为空」 */
    private static TenantAwarePostgresSaver newSaver() throws SQLException {
        PostgresSaver.Builder b = (PostgresSaver.Builder) PostgresSaver.builder()
                .stateSerializer(new WorkflowStateSerializer())
                // 表由本用例的 ensureTablesForCurrentTenant 负责建，构造期不建
                .createTables(false);
        return TenantAwarePostgresSaver.create(b, new TenantAwareDataSource(hikari));
    }

    private static <T> T withTenant(TenantWork<T> work) throws Exception {
        TenantContext.setTenantId(TENANT_ID);
        TenantContext.setSchema(SCHEMA);
        try {
            return work.run();
        } finally {
            TenantContext.clear();
        }
    }

    private interface TenantWork<T> {
        T run() throws Exception;
    }

    private static long countIndexByName(String indexName) throws SQLException {
        return scalarLong("SELECT COUNT(*) FROM pg_indexes WHERE schemaname = ? AND indexname = ?",
                SCHEMA, indexName);
    }

    private static long countIndexesOn(String tableName) throws SQLException {
        return scalarLong("SELECT COUNT(*) FROM pg_indexes WHERE schemaname = ? AND tablename = ?",
                SCHEMA, tableName);
    }

    /** checkpoint 两表上的全部索引（不含 workflow 业务表） */
    private static long countCheckpointIndexes() throws SQLException {
        return scalarLong("SELECT COUNT(*) FROM pg_indexes WHERE schemaname = ? "
                + "AND tablename IN ('graphcheckpoint', 'graphthread')", SCHEMA);
    }

    private static long scalarLong(String sql, String... params) throws SQLException {
        try (Connection c = hikari.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
