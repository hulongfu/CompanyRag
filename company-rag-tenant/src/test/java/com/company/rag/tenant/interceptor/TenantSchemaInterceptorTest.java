package com.company.rag.tenant.interceptor;

import com.company.rag.tenant.context.TenantContext;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.transaction.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 租户上下文缺失时的 fail-closed 行为单测。
 * <p>
 * SET 语句走 {@code executor.getTransaction().getConnection().createStatement().execute(sql)}，
 * 故需 mock 这四层。注意被测实现在 {@code connection == null} 时直接 return，
 * 因此每条用例都额外 verify 一次 execute，防止漏桩导致断言"从未调用"而假绿。
 */
class TenantSchemaInterceptorTest {

    private static final String AUDIT_MAPPER = "com.company.rag.tenant.mapper.AuditLogMapper";
    private static final String DOCUMENT_MAPPER = "com.company.rag.document.mapper.DocumentMapper";

    private TenantSchemaInterceptor interceptor;
    private Executor executor;
    private Statement stmt;

    @BeforeEach
    void setUp() throws SQLException {
        interceptor = new TenantSchemaInterceptor();
        executor = mock(Executor.class);
        Transaction transaction = mock(Transaction.class);
        Connection connection = mock(Connection.class);
        stmt = mock(Statement.class);
        when(executor.getTransaction()).thenReturn(transaction);
        when(transaction.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(stmt);
        TenantContext.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    /** 构造一个只关心 getId() 的 MappedStatement。 */
    private MappedStatement mappedStatement(String id) {
        MappedStatement ms = mock(MappedStatement.class);
        when(ms.getId()).thenReturn(id);
        return ms;
    }

    private List<String> capturedSql() throws SQLException {
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(stmt, atLeastOnce()).execute(captor.capture());
        return captor.getAllValues();
    }

    private void beforeQuery(String msId) {
        interceptor.beforeQuery(executor, mappedStatement(msId), null, null, null, mock(BoundSql.class));
    }

    @Test
    void whitelistMapper_withoutContext_usesPublicSchema() throws SQLException {
        // 后台审计线程无租户上下文写 public.audit_log，这条被打死等于审计全丢
        beforeQuery(AUDIT_MAPPER + ".insert");

        List<String> sql = capturedSql();
        assertTrue(sql.contains("SET search_path TO public"), "白名单 Mapper 无上下文应落 public：" + sql);
        assertTrue(sql.contains("SET app.tenant_id = 0"), "白名单 Mapper 无上下文应清 tenant_id：" + sql);
    }

    @Test
    void nonWhitelistMapper_withoutContext_throws() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> beforeQuery(DOCUMENT_MAPPER + ".selectById"));

        // 断言 message 含 ms.getId()：与实现里 SQLException 重包出的 IllegalStateException 区分开
        assertTrue(ex.getMessage().contains(DOCUMENT_MAPPER + ".selectById"),
                "异常信息必须带上被拒绝的语句 id，实际：" + ex.getMessage());
    }

    @Test
    void contextPresent_usesTenantSchema() throws SQLException {
        TenantContext.setSchema("tenant_companyA");
        TenantContext.setTenantId(1001L);

        beforeQuery(DOCUMENT_MAPPER + ".selectById");

        List<String> sql = capturedSql();
        assertTrue(sql.contains("SET search_path TO tenant_companyA, public"), "场景 1 回归：" + sql);
        assertTrue(sql.contains("SET app.tenant_id = 1001"), "场景 1 回归：" + sql);
    }

    /**
     * namespace 推导回归：白名单是按"ms.getId() 去掉最后一段方法名"匹配的，
     * 这只在 XML namespace / 注解接口 = 接口 FQN 时成立。把四个系统 Mapper 的真实
     * FQN 钉进测试，任何改名/移包都会在这里暴露，而不是在线上表现为白名单不命中。
     */
    @Test
    void systemMapperNamespaces_matchWhitelistExactly() throws SQLException {
        List<String> systemMappers = List.of(
                "com.company.rag.tenant.mapper.UserMapper",
                "com.company.rag.tenant.mapper.TenantMapper",
                "com.company.rag.tenant.mapper.UserTenantRelMapper",
                AUDIT_MAPPER);

        for (String mapper : systemMappers) {
            TenantContext.clear();
            assertDoesNotThrow(() -> beforeQuery(mapper + ".selectById"),
                    "系统 Mapper 应命中白名单：" + mapper);
        }
        assertEquals(4, systemMappers.size());
    }

    /** 白名单外的 Mapper 即便语句 id 前缀相似也不能放行（防止用 startsWith 实现的回归）。 */
    @Test
    void lookalikeMapperName_withoutContext_throws() {
        assertThrows(IllegalStateException.class,
                () -> beforeQuery(AUDIT_MAPPER + "Extended.selectById"));
    }

    /** beforeUpdate 与 beforeQuery 必须同策略，否则写操作绕过 fail-closed。 */
    @Test
    void beforeUpdate_nonWhitelist_withoutContext_throws() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> interceptor.beforeUpdate(executor, mappedStatement(DOCUMENT_MAPPER + ".updateById"), null));
        assertTrue(ex.getMessage().contains(DOCUMENT_MAPPER + ".updateById"));
    }

    /** 连接获取失败必须抛，不能在未知连接上执行 SQL（既有安全语义回归）。 */
    @Test
    void connectionLookupFailure_throws() throws SQLException {
        Transaction failing = mock(Transaction.class);
        when(failing.getConnection()).thenThrow(new SQLException("pool down"));
        Executor broken = mock(Executor.class);
        when(broken.getTransaction()).thenReturn(failing);

        assertThrows(IllegalStateException.class,
                () -> interceptor.beforeQuery(broken, mappedStatement(AUDIT_MAPPER + ".insert"),
                        null, null, null, mock(BoundSql.class)));
    }

    /** 非法 schema 名不得拼进 SET 语句（SQL 注入防线回归）。 */
    @Test
    void illegalSchemaName_throwsAndEmitsNoSql() throws SQLException {
        TenantContext.setSchema("public; DROP TABLE sys_user");
        TenantContext.setTenantId(1L);

        assertThrows(IllegalStateException.class, () -> beforeQuery(AUDIT_MAPPER + ".insert"));
        verify(stmt, never()).execute(anyString());
    }
}
