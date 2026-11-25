package com.company.rag.bootstrap;

import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import com.company.rag.tenant.service.impl.TenantServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 审批表 DDL 一致性守卫（双轨 DDL 漂移是本方案最高危风险点）。
 *
 * <p>审批异步化（方案 C）为 {@code tool_approval_request} 新增 8 列 + 2 索引，这些结构同时存在于
 * <b>两份</b>独立 DDL：</p>
 * <ol>
 *   <li>新建租户：tenant 模块 {@code TenantServiceImpl.buildCreateTableSql} / {@code buildCreateIndexSql}；</li>
 *   <li>存量租户：本模块 {@link SchemaMigrationConfig#migrateToolApprovalTable()} 的迁移语句。</li>
 * </ol>
 *
 * <p>两份只要有一处列名或索引名漂移，就会出现「新建租户能用、存量租户首次 GRAPH 落单即失败」
 * 或反之的隐性缺陷，且单侧单元测试完全抓不到。本类以<b>文本解析 + 集合比对</b>做机器守卫。
 * 放在 bootstrap 模块是因为只有它能同时看到两侧实现。</p>
 */
class ToolApprovalDdlConsistencyTest {

    /** 审批异步化新增的 8 列（两份 DDL 必须完全一致）。 */
    private static final Set<String> EXPECTED_NEW_COLUMNS = new LinkedHashSet<>(List.of(
            "tool_call_id", "thread_id", "approval_mode",
            "resume_state", "resume_attempts", "resume_epoch", "resume_started_at", "query_text"));

    /** 审批异步化新增的 2 个索引（唯一索引 toolcall 保证 §4.3 幂等）。 */
    private static final Set<String> EXPECTED_NEW_INDEXES = new LinkedHashSet<>(List.of(
            "tool_approval_toolcall", "tool_approval_thread"));

    private static final Pattern ADD_COLUMN = Pattern.compile(
            "ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\s+([a-z_][a-z0-9_]*)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CREATE_INDEX = Pattern.compile(
            "CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+IF\\s+NOT\\s+EXISTS\\s+idx_[a-z0-9_]*?_(tool_approval_[a-z]+)",
            Pattern.CASE_INSENSITIVE);

    /** 新建租户的建表段：必须含全部 8 个新列。 */
    @Test
    void newTenantCreateTableSql_hasAllEightNewColumns() {
        assertEquals(EXPECTED_NEW_COLUMNS, addedColumnsOf(newTenantCreateTableSql()),
                "buildCreateTableSql 的新增列集合与预期不一致");
    }

    /** 新建租户的索引段：必须含 2 个新索引（同段还有既有 status/time 索引，故用包含性断言），
     * 且唯一索引建在 tool_call_id 上。 */
    @Test
    void newTenantCreateIndexSql_hasBothNewIndexes() {
        String sql = newTenantCreateIndexSql();
        Set<String> actual = toolApprovalIndexesOf(sql);
        assertTrue(actual.containsAll(EXPECTED_NEW_INDEXES),
                "buildCreateIndexSql 缺少新索引，actual=" + actual + ", expected>=" + EXPECTED_NEW_INDEXES);
        assertTrue(sql.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_abc_tool_approval_toolcall"),
                "tool_call_id 上必须是 UNIQUE 索引（§4.3 幂等的唯一保障）");
        assertTrue(sql.contains("(tenant_id, tool_call_id)"), "唯一索引列必须是 (tenant_id, tool_call_id)");
    }

    /** 索引不得混进建表段（与既有 feedback 索引的约定一致）。 */
    @Test
    void newTenantIndexesNotInsideCreateTableSql() {
        String tableSql = newTenantCreateTableSql();
        assertTrue(!tableSql.contains("idx_tenant_abc_tool_approval_toolcall"),
                "索引应归 buildCreateIndexSql，不得落在 buildCreateTableSql");
        assertTrue(!tableSql.contains("idx_tenant_abc_tool_approval_thread"));
    }

    /** 存量租户迁移：列集合必须与新建租户完全相同（双轨一致性核心断言）。 */
    @Test
    void existingTenantMigrationColumns_matchNewTenantColumns() {
        assertEquals(addedColumnsOf(newTenantCreateTableSql()),
                addedColumnsOf(existingTenantMigrationSql()),
                "存量租户迁移与新建租户建表的 tool_approval_request 新增列集合不一致");
    }

    /** 存量租户迁移：索引集合必须与新建租户完全相同。 */
    @Test
    void existingTenantMigrationIndexes_matchNewTenantIndexes() {
        assertEquals(toolApprovalIndexesOf(newTenantCreateIndexSql()),
                toolApprovalIndexesOf(existingTenantMigrationSql()),
                "存量租户迁移与新建租户建表的 tool_approval_request 索引集合不一致");
    }

    /** 存量迁移必须用 ADD COLUMN IF NOT EXISTS（否则对已存在的表是 no-op，新增列永远落不了地）。 */
    @Test
    void existingTenantMigration_usesAddColumnIfNotExists() {
        String sql = existingTenantMigrationSql();
        for (String column : EXPECTED_NEW_COLUMNS) {
            assertTrue(sql.contains("ADD COLUMN IF NOT EXISTS " + column),
                    "存量迁移缺少 ADD COLUMN IF NOT EXISTS " + column);
        }
    }

    /** 逐条执行的前提：语句列表不得含空语句，且每条已无格式化占位符。 */
    @Test
    void existingTenantMigrationStatementsAreNonEmptyAndSplittable() {
        List<String> statements = existingTenantMigrationStatements();
        assertTrue(statements.size() > 10, "迁移语句条数异常偏少：" + statements.size());
        assertTrue(statements.stream().noneMatch(String::isBlank), "存在空语句");
        assertTrue(statements.stream().noneMatch(s -> s.contains("%1$s") || s.contains("%s")),
                "存在未替换的格式化占位符");
    }

    // ---------------------------------------------------------------- 辅助

    private TenantServiceImpl newTenantService() {
        // @RequiredArgsConstructor 顺序：tenantMapper, userMapper, userTenantRelMapper, jdbcTemplate, auditLogService
        return new TenantServiceImpl(
                mock(TenantMapper.class),
                mock(UserMapper.class),
                mock(UserTenantRelMapper.class),
                mock(JdbcTemplate.class),
                mock(AuditLogService.class));
    }

    private String newTenantCreateTableSql() {
        return invokeTenantDdl("buildCreateTableSql");
    }

    private String newTenantCreateIndexSql() {
        return invokeTenantDdl("buildCreateIndexSql");
    }

    /** 两个 DDL 构造方法在 tenant 模块是包私有（仅同包测试可见），跨模块只能反射调用。 */
    private String invokeTenantDdl(String methodName) {
        try {
            Method m = TenantServiceImpl.class.getDeclaredMethod(methodName, String.class);
            m.setAccessible(true);
            return (String) m.invoke(newTenantService(), "tenant_abc");
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法反射调用 TenantServiceImpl#" + methodName, e);
        }
    }

    /** 反射调用本模块的私有迁移语句构造器，取单 schema 的完整 DDL 文本。 */
    private String existingTenantMigrationSql() {
        return String.join(";\n", existingTenantMigrationStatements());
    }

    private List<String> existingTenantMigrationStatements() {
        SchemaMigrationConfig config = new SchemaMigrationConfig(mock(JdbcTemplate.class));
        try {
            Method m = SchemaMigrationConfig.class
                    .getDeclaredMethod("toolApprovalMigrationStatements", String.class);
            m.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<String> statements = (List<String>) m.invoke(config, "tenant_abc");
            return statements;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法反射调用 toolApprovalMigrationStatements", e);
        }
    }

    private Set<String> addedColumnsOf(String sql) {
        Set<String> columns = new LinkedHashSet<>();
        Matcher m = ADD_COLUMN.matcher(sql);
        while (m.find()) {
            columns.add(m.group(1).toLowerCase());
        }
        return columns;
    }

    private Set<String> toolApprovalIndexesOf(String sql) {
        Set<String> indexes = new LinkedHashSet<>();
        Matcher m = CREATE_INDEX.matcher(sql);
        while (m.find()) {
            indexes.add(m.group(1).toLowerCase());
        }
        return indexes;
    }
}