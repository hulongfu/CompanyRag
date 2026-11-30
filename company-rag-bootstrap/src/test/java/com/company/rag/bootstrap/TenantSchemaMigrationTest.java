package com.company.rag.bootstrap;

import com.company.rag.bootstrap.TenantSchemaMigration.Action;
import com.company.rag.bootstrap.TenantSchemaMigration.EnumerationFailure;
import com.company.rag.bootstrap.TenantSchemaMigration.EnumerationReporter;
import com.company.rag.bootstrap.TenantSchemaMigration.FailureReporter;
import com.company.rag.bootstrap.TenantSchemaMigration.FatalReporter;
import com.company.rag.bootstrap.TenantSchemaMigration.OwnerPolicy;
import com.company.rag.bootstrap.TenantSchemaMigration.Outcome;
import com.company.rag.bootstrap.TenantSchemaMigration.Reporters;
import com.company.rag.bootstrap.TenantSchemaMigration.Result;
import com.company.rag.bootstrap.TenantSchemaMigration.SchemaFailure;
import com.company.rag.bootstrap.TenantSchemaMigration.Spec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.List;

import static com.company.rag.bootstrap.TenantSchemaMigration.EnumerationFailure.FAIL_FAST;
import static com.company.rag.bootstrap.TenantSchemaMigration.EnumerationFailure.PROPAGATE;
import static com.company.rag.bootstrap.TenantSchemaMigration.EnumerationFailure.SWALLOW;
import static com.company.rag.bootstrap.TenantSchemaMigration.OwnerPolicy.ALWAYS_WARN;
import static com.company.rag.bootstrap.TenantSchemaMigration.OwnerPolicy.DOWNGRADE;
import static com.company.rag.bootstrap.TenantSchemaMigration.OwnerPolicy.STRICT;
import static com.company.rag.bootstrap.TenantSchemaMigration.SchemaFailure.ABORT;
import static com.company.rag.bootstrap.TenantSchemaMigration.SchemaFailure.CONTINUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 骨架自身的契约测试：3 个策略开关（SchemaFailure / OwnerPolicy / EnumerationFailure）的
 * 各取值组合，外加两处 fail-fast 抛点、回调时点与计数口径。
 *
 * <p>骨架本身不含 DDL，故这里全部用 mock 的 {@link Action} 与三个回调断言"流程形状"，
 * 不依赖任何真实 SQL；9 条 runner 的真实行为由 {@code SchemaMigrationRunnerCoverageTest} 兜住。</p>
 */
class TenantSchemaMigrationTest {

    /** 权限类异常样本：文案取自 PostgreSQL 的 must be owner。 */
    private static final RuntimeException OWNER_ERROR = new RuntimeException("must be owner of table rag_session");
    private static final RuntimeException PLAIN_ERROR = new RuntimeException("syntax error at or near \"X\"");

    private JdbcTemplate jdbcTemplate;
    private Action action;
    private FailureReporter failureReporter;
    private FatalReporter fatalReporter;
    private EnumerationReporter enumerationReporter;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        action = mock(Action.class);
        failureReporter = mock(FailureReporter.class);
        fatalReporter = mock(FatalReporter.class);
        enumerationReporter = mock(EnumerationReporter.class);
    }

    private void stubSchemas(String... schemas) {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(Arrays.asList(schemas));
    }

    private Spec spec(SchemaFailure schemaFailure, OwnerPolicy ownerPolicy,
                      EnumerationFailure enumerationFailure) {
        return new Spec("demo_table", schemaFailure, ownerPolicy, enumerationFailure);
    }

    private Reporters reporters() {
        return new Reporters(failureReporter, fatalReporter, enumerationReporter);
    }

    private TenantSchemaMigration migration(Spec spec) {
        return new TenantSchemaMigration(jdbcTemplate, spec, action, reporters());
    }

    // ------------------------------------------------------ SchemaFailure 维度

    @Test
    void continue_firstSchemaFails_stillVisitsRemainingSchemas() throws Exception {
        stubSchemas("tenant_a", "tenant_b", "tenant_c");
        when(action.apply("tenant_a")).thenThrow(PLAIN_ERROR);

        assertThatCode(() -> migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run())
                .doesNotThrowAnyException();

        verify(action).apply("tenant_b");
        verify(action).apply("tenant_c");
    }

    @Test
    void abort_firstSchemaFails_stopsBeforeRemainingSchemas() throws Exception {
        stubSchemas("tenant_a", "tenant_b", "tenant_c");
        when(action.apply("tenant_a")).thenThrow(PLAIN_ERROR);

        Result result = migration(spec(ABORT, DOWNGRADE, SWALLOW)).run();

        verify(action, never()).apply("tenant_b");
        verify(action, never()).apply("tenant_c");
        assertThat(result.failedSchemas()).containsExactly("tenant_a");
    }

    // ------------------------------------------------------ throwIfFailed

    @Test
    void throwIfFailed_messageCarriesSpecNameAndFailedSchema() {
        Spec spec = spec(CONTINUE, STRICT, FAIL_FAST);

        assertThatThrownBy(() -> TenantSchemaMigration.throwIfFailed(spec,
                new Result(1, 0, List.of("tenant_bad"), true)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("demo_table")
                .hasMessageContaining("tenant_bad");

        assertThatCode(() -> TenantSchemaMigration.throwIfFailed(spec,
                new Result(2, 0, List.of(), true))).doesNotThrowAnyException();
    }

    @Test
    void swallow_failuresDoNotThrow() throws Exception {
        stubSchemas("tenant_a");
        when(action.apply("tenant_a")).thenThrow(PLAIN_ERROR);

        assertThatCode(() -> migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run())
                .doesNotThrowAnyException();
    }

    // ------------------------------------------------------ 白名单

    @Test
    void illegalSchemaName_neverReachesActionAndIsNotCountedAsFailure() throws Exception {
        stubSchemas("tenant_bad; DROP TABLE x", null);

        Result result = migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();

        // 用 any() 而非 anyString()：后者不匹配 null，会让"骨架把 null 传给 Action"漏检
        verify(action, never()).apply(any());
        assertThat(result.failedSchemas()).isEmpty();
        assertThat(result.processed()).isZero();
    }

    // ------------------------------------------------------ OwnerPolicy 三态

    @Test
    void ownerPolicyDowngrade_excludesFromFailedAndReportsOwnerFlag() throws Exception {
        stubSchemas("tenant_a");
        when(action.apply("tenant_a")).thenThrow(OWNER_ERROR);

        Result result = migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();

        assertThat(result.failedSchemas()).isEmpty();
        verify(failureReporter).onSchemaFailure(eq("tenant_a"), eq(OWNER_ERROR), eq(true));
    }

    @Test
    void ownerPolicyStrict_countsOwnerErrorAsFailure() throws Exception {
        stubSchemas("tenant_a");
        when(action.apply("tenant_a")).thenThrow(OWNER_ERROR);

        Result result = migration(spec(CONTINUE, STRICT, PROPAGATE)).run();

        assertThat(result.failedSchemas()).containsExactly("tenant_a");
        verify(failureReporter).onSchemaFailure(eq("tenant_a"), eq(OWNER_ERROR), eq(true));
    }

    @Test
    void ownerPolicyAlwaysWarn_treatsEveryErrorAsWarnAndNeverFails() throws Exception {
        stubSchemas("tenant_a");
        when(action.apply("tenant_a")).thenThrow(PLAIN_ERROR);

        Result result = migration(spec(CONTINUE, ALWAYS_WARN, PROPAGATE)).run();

        assertThat(result.failedSchemas()).isEmpty();
        // ALWAYS_WARN 下骨架不做权限判定，该旗标恒为 false（spec 硬约束 3）
        verify(failureReporter).onSchemaFailure(eq("tenant_a"), eq(PLAIN_ERROR), eq(false));
    }

    @Test
    void nonOwnerError_underStrict_isCountedAndThrowIfFailedThrows() throws Exception {
        stubSchemas("tenant_a");
        when(action.apply("tenant_a")).thenThrow(PLAIN_ERROR);
        Spec spec = spec(CONTINUE, STRICT, PROPAGATE);

        Result result = migration(spec).run();

        assertThat(result.failedSchemas()).containsExactly("tenant_a");
        verify(failureReporter).onSchemaFailure(eq("tenant_a"), eq(PLAIN_ERROR), eq(false));
        assertThatThrownBy(() -> TenantSchemaMigration.throwIfFailed(spec, result))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void noTenantSchema_isNoOpAndDoesNotThrow() throws Exception {
        stubSchemas();

        assertThatCode(() -> migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run())
                .doesNotThrowAnyException();

        verify(action, never()).apply(any());
    }

    @Test
    void schemaQuery_usesInformationSchemaSchemataWithTenantPrefix() {
        stubSchemas("tenant_a");

        migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForList(sql.capture(), eq(String.class));
        // 不比对整串：允许空白微调，只钉"枚举源是 information_schema.schemata + tenant_% 前缀"
        assertThat(sql.getValue()).contains("information_schema.schemata").contains("tenant_%");
    }

    // ------------------------------------------------------ ABORT 与其余开关的正交性

    @Test
    void abortWithSwallow_stopsButDoesNotThrow() throws Exception {
        stubSchemas("tenant_a", "tenant_b", "tenant_c");
        when(action.apply("tenant_a")).thenThrow(PLAIN_ERROR);

        // ABORT 决定"是否中断遍历"，SWALLOW 决定"是否抛"——两者正交，ABORT 不隐含抛
        assertThatCode(() -> migration(spec(ABORT, DOWNGRADE, SWALLOW)).run())
                .doesNotThrowAnyException();

        verify(action, never()).apply("tenant_b");
        assertThat(migration(spec(ABORT, DOWNGRADE, SWALLOW)).run().failedSchemas())
                .containsExactly("tenant_a");
    }

    @Test
    void abortWithOwnerDowngrade_stopsTraversalDespiteNotCountedAsFailure() throws Exception {
        stubSchemas("tenant_a", "tenant_b");
        when(action.apply("tenant_a")).thenThrow(OWNER_ERROR);

        Result result = migration(spec(ABORT, DOWNGRADE, SWALLOW)).run();

        // ABORT 优先于权限类降级：不计失败也不能让遍历继续（spec 硬约束 5）
        verify(action, times(1)).apply(any());
        assertThat(result.failedSchemas()).isEmpty();
        assertThat(result.processed()).isZero();
    }

    // ------------------------------------------------------ 枚举阶段失败三态

    @Test
    void enumerationFailure_propagate_rethrowsWithoutReporting() throws Exception {
        RuntimeException enumerationError = new RuntimeException("connection refused");
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenThrow(enumerationError);

        assertThatThrownBy(() -> migration(spec(CONTINUE, DOWNGRADE, PROPAGATE)).run())
                .isSameAs(enumerationError);

        verify(fatalReporter, never()).onEnumerationFailure(enumerationError);
        verify(action, never()).apply(any());
    }

    @Test
    void enumerationFailure_swallow_reportsAndReturnsEmptyResult() {
        RuntimeException enumerationError = new RuntimeException("connection refused");
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenThrow(enumerationError);

        Result result = migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();

        verify(fatalReporter, times(1)).onEnumerationFailure(enumerationError);
        assertThat(result.processed()).isZero();
        assertThat(result.skipped()).isZero();
        assertThat(result.failedSchemas()).isEmpty();
        // completed=false 钉住 #1/#2/#3/#5 现状：枚举失败时汇总日志根本不打印
        assertThat(result.completed()).isFalse();
    }

    @Test
    void enumerationFailure_failFast_reportsThenWrapsInIllegalState() {
        RuntimeException enumerationError = new RuntimeException("connection refused");
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenThrow(enumerationError);

        assertThatThrownBy(() -> migration(spec(CONTINUE, STRICT, FAIL_FAST)).run())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("demo_table")
                .hasMessageContaining("表迁移失败")
                .hasCause(enumerationError);

        verify(fatalReporter, times(1)).onEnumerationFailure(enumerationError);
    }

    // ------------------------------------------------------ 回调时点与次数

    @Test
    void enumerationReporter_calledBeforeAnyActionWithRawList() throws Exception {
        stubSchemas("tenant_a", "tenant_bad; DROP TABLE x", "tenant_c");
        when(action.apply(anyString())).thenReturn(Outcome.migrated());

        migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();

        InOrder inOrder = inOrder(enumerationReporter, action);
        inOrder.verify(enumerationReporter)
                .onEnumerated(List.of("tenant_a", "tenant_bad; DROP TABLE x", "tenant_c"));
        inOrder.verify(action, times(2)).apply(anyString());
        verify(enumerationReporter, times(1)).onEnumerated(any());
    }

    @Test
    void failureReporter_calledExactlyOncePerFailedSchema() throws Exception {
        stubSchemas("tenant_a", "tenant_b", "tenant_c");
        when(action.apply(anyString())).thenThrow(PLAIN_ERROR);

        migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();
        verify(failureReporter, times(3)).onSchemaFailure(anyString(), eq(PLAIN_ERROR), eq(false));

        migration(spec(ABORT, DOWNGRADE, SWALLOW)).run();
        // ABORT 中断时只对中断那一个回调一次，不得为未遍历的 schema 补打
        verify(failureReporter, times(4)).onSchemaFailure(anyString(), eq(PLAIN_ERROR), eq(false));
    }

    @Test
    void abort_reportsCompletedFalse() throws Exception {
        stubSchemas("tenant_a", "tenant_b");
        when(action.apply(anyString())).thenThrow(PLAIN_ERROR);

        assertThat(migration(spec(ABORT, DOWNGRADE, SWALLOW)).run().completed()).isFalse();
        // CONTINUE 下全部失败仍算"走完正常流程"，汇总日志照打
        assertThat(migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run().completed()).isTrue();
    }

    @Test
    void enumerationFailure_neverCallsEnumerationReporter() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenThrow(new RuntimeException("connection refused"));

        assertThatCode(() -> migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run())
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> migration(spec(CONTINUE, STRICT, FAIL_FAST)).run())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> migration(spec(CONTINUE, DOWNGRADE, PROPAGATE)).run())
                .isInstanceOf(RuntimeException.class);

        // 拿不到列表就不该回调枚举成功
        verify(enumerationReporter, never()).onEnumerated(any());
        // fatalReporter 次数按硬约束 8：SWALLOW 1 次、FAIL_FAST 1 次、PROPAGATE 0 次
        verify(fatalReporter, times(2)).onEnumerationFailure(any());
    }

    // ------------------------------------------------------ 计数口径

    @Test
    void processedAndSkipped_areCountedFromActionOutcome() throws Exception {
        stubSchemas("tenant_a", "tenant_b", "tenant_c");
        when(action.apply("tenant_a")).thenReturn(Outcome.migrated());
        when(action.apply("tenant_b")).thenReturn(Outcome.skipped());
        when(action.apply("tenant_c")).thenThrow(PLAIN_ERROR);

        Result result = migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();

        assertThat(result.processed()).isEqualTo(1);
        assertThat(result.skipped()).isEqualTo(1);
        assertThat(result.failedSchemas()).containsExactly("tenant_c");

        // 硬约束 6：权限类降级同样两者都不计，否则 #3 的「处理 N 个」会比现状大
        stubSchemas("tenant_a");
        when(action.apply("tenant_a")).thenThrow(OWNER_ERROR);
        Result downgraded = migration(spec(CONTINUE, DOWNGRADE, SWALLOW)).run();
        assertThat(downgraded.processed()).isZero();
        assertThat(downgraded.skipped()).isZero();
    }
}
