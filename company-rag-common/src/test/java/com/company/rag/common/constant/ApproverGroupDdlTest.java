package com.company.rag.common.constant;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审批分组两表 DDL 的机器守卫（spec §7 第一行）。
 *
 * <p>口径沿用 {@link WorkflowDdlTest}：V11 用 {@code %1$I}、{@link ApproverGroupDdl} 用 {@code %1$s}
 * （两者各自对齐 V7 与 WorkflowDdl 的现状模板），渲染结果相同但原文不同，
 * 故只比对「不含 schema 的片段」，另对索引名模板做双侧断言锁死前缀一致。</p>
 */
class ApproverGroupDdlTest {

    /** 与 WorkflowDdlTest.PLACEHOLDER 同式：渲染后不得残留任何 %s / %1$s */
    private static final Pattern PLACEHOLDER = Pattern.compile("%(?:\\d+\\$)?s");

    private static final List<String> GROUP_COLUMNS = List.of(
            "id BIGSERIAL PRIMARY KEY",
            "tenant_id BIGINT NOT NULL",
            "name VARCHAR(64) NOT NULL",
            "created_at TIMESTAMP DEFAULT now()",
            "updated_at TIMESTAMP DEFAULT now()");

    private static final List<String> MEMBER_COLUMNS = List.of(
            "id BIGSERIAL PRIMARY KEY",
            "tenant_id BIGINT NOT NULL",
            "group_id BIGINT NOT NULL",
            "user_id BIGINT NOT NULL",
            "created_at TIMESTAMP DEFAULT now()");

    private static String readClasspath(String path) throws Exception {
        try (InputStream in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void build_createsBothTablesInGivenSchema() {
        String ddl = ApproverGroupDdl.build("tenant_a");
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.approver_group ("));
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.approver_group_member ("));
        for (String col : GROUP_COLUMNS) {
            assertTrue(ddl.contains(col), "approver_group 缺列定义：" + col);
        }
        for (String col : MEMBER_COLUMNS) {
            assertTrue(ddl.contains(col), "approver_group_member 缺列定义：" + col);
        }
    }

    @Test
    void build_indexesAreSchemaPrefixedAndIdempotent() {
        String ddl = ApproverGroupDdl.build("tenant_a");
        // 索引名 schema 内唯一：不带前缀会跨租户 schema 撞名（第二个租户建表必失败）
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_a_approver_group_name "
                + "ON tenant_a.approver_group (name)"));
        assertTrue(ddl.contains("CREATE INDEX IF NOT EXISTS idx_tenant_a_approver_group_mem_gid "
                + "ON tenant_a.approver_group_member (group_id)"));
        assertTrue(ddl.contains("CREATE INDEX IF NOT EXISTS idx_tenant_a_approver_group_mem_uid "
                + "ON tenant_a.approver_group_member (user_id)"));
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_a_approver_group_mem_uniq "
                + "ON tenant_a.approver_group_member (group_id, user_id)"));
        assertFalse(ddl.contains("CREATE INDEX idx_"), "存在无 IF NOT EXISTS 的 CREATE INDEX");
        assertFalse(ddl.contains("CREATE UNIQUE INDEX idx_"), "存在无 IF NOT EXISTS 的 CREATE UNIQUE INDEX");
    }

    /** spec §3.3 断言②：DDL 必须自带 RLS + GRANT，否则新建租户得到「表建好但 app 无权限」的半残 schema。 */
    @Test
    void build_carriesOwnRlsPolicyAndGrants() {
        String ddl = ApproverGroupDdl.build("tenant_a");
        for (String table : List.of("approver_group", "approver_group_member")) {
            assertTrue(ddl.contains("ALTER TABLE tenant_a." + table + " ENABLE ROW LEVEL SECURITY"), table);
            assertTrue(ddl.contains("ALTER TABLE tenant_a." + table + " FORCE ROW LEVEL SECURITY"), table);
            assertTrue(ddl.contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a." + table
                    + " TO company_rag_app"), table);
            assertTrue(ddl.contains("GRANT USAGE, SELECT ON SEQUENCE tenant_a." + table
                    + "_id_seq TO company_rag_app"), table);
        }
        assertTrue(ddl.contains("DROP POLICY IF EXISTS tenant_isolation_approver_group "
                + "ON tenant_a.approver_group"));
        assertTrue(ddl.contains("CREATE POLICY tenant_isolation_approver_group ON tenant_a.approver_group"));
        assertTrue(ddl.contains("DROP POLICY IF EXISTS tenant_isolation_approver_group_member "
                + "ON tenant_a.approver_group_member"));
        assertTrue(ddl.contains("CREATE POLICY tenant_isolation_approver_group_member "
                + "ON tenant_a.approver_group_member"));
        // policy 条件必须走 current_tenant_id()，与其它租户表同构（禁止硬编码租户）
        assertTrue(ddl.contains("USING (tenant_id = current_tenant_id())"));
        assertTrue(ddl.contains("WITH CHECK (tenant_id = current_tenant_id())"));
    }

    @Test
    void build_leavesNoUnrenderedPlaceholder() {
        Matcher matcher = PLACEHOLDER.matcher(ApproverGroupDdl.build("tenant_abc_123"));
        assertFalse(matcher.find(), "模板存在未渲染的占位符");
    }

    @Test
    void v11MigrationCoversSameColumnsIndexesPoliciesAndGrants() throws Exception {
        String v11 = readClasspath("migrations/V11__approver_group.sql");
        for (String col : GROUP_COLUMNS) {
            assertTrue(v11.contains(col), "V11 缺 approver_group 列定义：" + col);
        }
        for (String col : MEMBER_COLUMNS) {
            assertTrue(v11.contains(col), "V11 缺 approver_group_member 列定义：" + col);
        }
        // 索引名模板与 DDL 类必须同前缀，否则两条路径各建一套索引
        for (String suffix : List.of("_approver_group_name", "_approver_group_mem_gid",
                "_approver_group_mem_uid", "_approver_group_mem_uniq")) {
            assertTrue(v11.contains("idx_%1$s" + suffix), "V11 索引名模板缺前缀写法：" + suffix);
            assertTrue(ApproverGroupDdl.build("tenant_a").contains("idx_tenant_a" + suffix),
                    "ApproverGroupDdl 索引名与 V11 不同源：" + suffix);
        }
        assertTrue(v11.contains("tenant_isolation_approver_group"));
        assertTrue(v11.contains("tenant_isolation_approver_group_member"));
        assertTrue(v11.contains("TO company_rag_app"));
        // 存量租户遍历：与 V7 同款 schemata 枚举，漏掉则老租户永远没有这两张表
        assertTrue(v11.contains("WHERE schema_name LIKE 'tenant_%'"));
        assertFalse(v11.contains("%s"), "V11 存在未带位置参数的裸 %s 占位符");
    }

    @Test
    void initSqlArchiveContainsBothTables() throws Exception {
        String initSql = readClasspath("init.sql");
        assertTrue(initSql.contains("CREATE TABLE IF NOT EXISTS approver_group ("),
                "sql/init.sql 缺 approver_group 结构存档");
        assertTrue(initSql.contains("CREATE TABLE IF NOT EXISTS approver_group_member ("),
                "sql/init.sql 缺 approver_group_member 结构存档");
        assertTrue(initSql.contains("tenant_isolation_approver_group"));
    }
}