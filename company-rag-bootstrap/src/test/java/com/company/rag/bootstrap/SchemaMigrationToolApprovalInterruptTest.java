package com.company.rag.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审批表启动迁移的容错行为（spec §7-16「DDL 不中断」）。
 *
 * <p>「单租户失败」与「整体失败」是两件事：单个 schema 抛异常必须继续跑完其余 schema
 * （否则一个坏租户会让所有租户永远缺列），但汇总后仍要 fail-fast（否则带病启动，
 * 首次挂起落单直接报「column does not exist」）。
 */
class SchemaMigrationToolApprovalInterruptTest {

    private static final List<String> SEVEN_COLUMNS = List.of(
            "tool_call_id", "thread_id", "approval_mode",
            "resume_state", "resume_attempts", "resume_epoch", "resume_started_at", "query_text");

    private JdbcTemplate jdbcTemplate;
    private SchemaMigrationConfig config;

    /** 还原用：测试前该 logger 的原始级别（可能为 null，表示继承父级）。 */
    private Level originalLevel;

    @BeforeEach
    void setUp() {
        // 本类用例刻意构造失败路径，SchemaMigrationConfig 会把每个租户的失败打成 ERROR，
        // 淹没真正的断言失败信息；这里仅在本测试类内静音，@AfterEach 还原，避免影响其它测试。
        Logger configLogger = (Logger) LoggerFactory.getLogger(SchemaMigrationConfig.class);
        originalLevel = configLogger.getLevel();
        configLogger.setLevel(Level.OFF);

        jdbcTemplate = mock(JdbcTemplate.class);
        config = new SchemaMigrationConfig(jdbcTemplate);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(SchemaMigrationConfig.class)).setLevel(originalLevel);
    }

    /**
     * 两个 {@code queryForList} 重载按实参形状分别桩化：2 参是 schema 枚举，
     * 3 参是 {@code assertToolApprovalColumnsPresent} 的列存在性查询。
     */
    private void stubSchemas(List<String> schemas) {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(schemas);
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), anyString()))
                .thenReturn(SEVEN_COLUMNS);
    }

    @Test
    void migrateToolApproval_firstSchemaFails_stillMigratesRemainingSchemas() {
        stubSchemas(List.of("tenant_bad", "tenant_good"));
        // 第 1 个租户的 DDL 直接抛异常（模拟权限不足 / 表被锁）
        doAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("tenant_bad.")) {
                throw new RuntimeException("模拟 tenant_bad 权限不足");
            }
            return null;
        }).when(jdbcTemplate).execute(anyString());

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> config.migrateToolApprovalTable().run(null));

        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate, atLeastOnce()).execute(executed.capture());
        long goodStatements = executed.getAllValues().stream()
                .filter(sql -> sql.contains("tenant_good."))
                .count();
        assertTrue(goodStatements >= 2,
                "第 1 个租户失败后，后续租户必须继续迁移，实际 tenant_good 语句数=" + goodStatements);
        // 汇总 fail-fast：不允许带病启动
        assertTrue(thrown.getMessage().contains("tenant_bad"), thrown.getMessage());
    }

    @Test
    void migrateToolApproval_missingColumn_failsFastAndStillCoversOtherSchemas() {
        stubSchemas(List.of("tenant_bad", "tenant_good"));
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), anyString()))
                .thenAnswer(inv -> "tenant_bad".equals(inv.getArgument(2))
                        ? List.of("tool_call_id")
                        : SEVEN_COLUMNS);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> config.migrateToolApprovalTable().run(null));

        assertTrue(thrown.getMessage().contains("tenant_bad"), thrown.getMessage());
        // 列校验不是「一失败就 break」：其余租户仍要被检查
        verify(jdbcTemplate).queryForList(anyString(), eq(String.class), eq("tenant_good"));
    }

    @Test
    void migrateToolApproval_illegalSchemaName_isSkippedWithoutAnyDdl() {
        // 非法名走 continue 跳过，不计入 failedSchemas，因此既不建表也不影响启动
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));
        List<String> executedSql = new ArrayList<>();
        doAnswer(inv -> {
            executedSql.add(inv.getArgument(0));
            return null;
        }).when(jdbcTemplate).execute(anyString());

        assertDoesNotThrow(() -> config.migrateToolApprovalTable().run(null));

        assertTrue(executedSql.isEmpty(), "非法 schema 名不得进入 DDL：" + executedSql);
    }

    @Test
    void migrateToolApproval_allSchemasSucceed_executesPerSchemaAndDoesNotThrow() {
        stubSchemas(List.of("tenant_a", "tenant_b"));
        List<String> executedSql = new ArrayList<>();
        doAnswer(inv -> {
            executedSql.add(inv.getArgument(0));
            return null;
        }).when(jdbcTemplate).execute(anyString());

        assertDoesNotThrow(() -> config.migrateToolApprovalTable().run(null));

        boolean hasTenantA = executedSql.stream().anyMatch(s -> s.contains("tenant_a."));
        boolean hasTenantB = executedSql.stream().anyMatch(s -> s.contains("tenant_b."));
        assertTrue(hasTenantA, "tenant_a 应有 DDL");
        assertTrue(hasTenantB, "tenant_b 应有 DDL");
        // 逐条执行（非整串提交）：失败可定位到具体语句
        assertTrue(executedSql.stream().noneMatch(s -> s.contains("; CREATE TABLE")),
                "不得把多条语句拼成一串提交");
    }
}
