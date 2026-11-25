package com.company.rag.tenant.service.impl;

import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 新建租户 DDL 守卫：{@code tool_approval_request} 的 8 个新列 + 2 个新索引必须完整出现在
 * {@link TenantServiceImpl} 的建表/建索引方法中。
 *
 * <p>跨模块的「新建租户 vs 存量租户迁移」双轨一致性由 bootstrap 模块的
 * {@code com.company.rag.bootstrap.ToolApprovalDdlConsistencyTest} 负责（只有它能同时看到两侧实现）；
 * 本类只守 tenant 侧这一半，保证 tenant 模块自身可独立回归。</p>
 */
class ToolApprovalDdlConsistencyTest {

    /** 审批异步化新增的 8 列（resume_epoch 用于按审批轮次划断续跑次数）。 */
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

    /** 建表段必须含全部 8 个新列。 */
    @Test
    void createTableSql_hasAllEightNewColumns() {
        assertEquals(EXPECTED_NEW_COLUMNS, addedColumnsOf(createTableSql()),
                "buildCreateTableSql 的新增列集合与预期不一致");
    }

    /** 索引段必须含 2 个新索引（同段还有既有 status/time 索引，故用包含性断言），且 tool_call_id 上是 UNIQUE。 */
    @Test
    void createIndexSql_hasBothNewIndexes() {
        String sql = createIndexSql();
        Set<String> actual = toolApprovalIndexesOf(sql);
        assertTrue(actual.containsAll(EXPECTED_NEW_INDEXES),
                "buildCreateIndexSql 缺少新索引，actual=" + actual + ", expected>=" + EXPECTED_NEW_INDEXES);
        assertTrue(sql.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_abc_tool_approval_toolcall"),
                "tool_call_id 上必须是 UNIQUE 索引（§4.3 幂等的唯一保障）");
        assertTrue(sql.contains("(tenant_id, tool_call_id)"), "唯一索引列必须是 (tenant_id, tool_call_id)");
    }

    /** 索引不得混进建表段（与既有 feedback 索引的约定一致，避免重复执行建索引语句）。 */
    @Test
    void indexesNotInsideCreateTableSql() {
        String tableSql = createTableSql();
        assertFalse(tableSql.contains("idx_tenant_abc_tool_approval_toolcall"),
                "索引应归 buildCreateIndexSql，不得落在 buildCreateTableSql");
        assertFalse(tableSql.contains("idx_tenant_abc_tool_approval_thread"));
    }

    /** 两段 SQL 都不得残留未替换的格式化占位符（占位符数与实参个数不匹配会直接抛 MissingFormatArgument）。 */
    @Test
    void noUnresolvedFormatPlaceholders() {
        assertFalse(createTableSql().contains("%s"), "buildCreateTableSql 残留 %s 占位符");
        assertFalse(createTableSql().contains("%1$s"), "buildCreateTableSql 残留 %1$s 占位符");
        assertFalse(createIndexSql().contains("%s"), "buildCreateIndexSql 残留 %s 占位符");
        assertFalse(createIndexSql().contains("%1$s"), "buildCreateIndexSql 残留 %1$s 占位符");
    }

    /** 索引名必须带上真实 schema 名前缀（多租户隔离，不能出现无前缀索引）。 */
    @Test
    void indexNamesAreSchemaPrefixed() {
        String sql = createIndexSql();
        assertTrue(sql.contains("idx_tenant_abc_tool_approval_toolcall"));
        assertTrue(sql.contains("idx_tenant_abc_tool_approval_thread"));
    }

    /**
     * 占位符个数 == 实参个数。
     *
     * <p>两个方法都在方法体内 {@code .formatted(...)}，实参不在外部可见，故以「调用不抛异常」作为等价断言：
     * 占位符多一个即抛 {@code MissingFormatArgumentException}，少一个则下面 {@code noUnresolvedFormatPlaceholders}
     * 会抓到残留占位符。两条合起来即覆盖「计数相等」。</p>
     */
    @Test
    void formatPlaceholdersMatchArguments() {
        assertDoesNotThrow(this::createTableSql, "buildCreateTableSql 占位符与实参个数不匹配");
        assertDoesNotThrow(this::createIndexSql, "buildCreateIndexSql 占位符与实参个数不匹配");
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

    private String createTableSql() {
        return newTenantService().buildCreateTableSql("tenant_abc");
    }

    private String createIndexSql() {
        return newTenantService().buildCreateIndexSql("tenant_abc");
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