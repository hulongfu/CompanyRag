package com.company.rag.document.pipeline;

import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.interceptor.TenantSchemaInterceptor;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.transaction.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 文档 Mapper 的 fail-closed 不变式：文档表只存在于租户 schema，任何"租户上下文缺失"的
 * 访问都必须被 {@link TenantSchemaInterceptor} 拒绝，而不是静默落到 public schema。
 * <p>
 * 语句 id 用 {@code XxxMapper.class.getName()} 拼出来而不是写死字符串：Mapper 改名或移包时
 * 本测试自动跟随，不会退化成一条永远为真的假绿断言。这也是它放在 document 模块而不是
 * tenant 模块的原因 —— document 依赖 tenant，反向不成立，跨模块只能靠 class 引用而非字面量。
 */
class DocumentMapperFailClosedTest {

    private TenantSchemaInterceptor interceptor;
    private Executor executor;

    @BeforeEach
    void setUp() throws SQLException {
        interceptor = new TenantSchemaInterceptor();
        executor = mock(Executor.class);
        Transaction transaction = mock(Transaction.class);
        Connection connection = mock(Connection.class);
        when(executor.getTransaction()).thenReturn(transaction);
        when(transaction.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        TenantContext.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void assertRejects(Class<?> mapperClass, String methodName) {
        String statementId = mapperClass.getName() + "." + methodName;

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> interceptor.beforeQuery(executor, mappedStatement(statementId), null, null, null, null),
                "文档 Mapper 在无租户上下文时必须被拒绝：" + statementId);
        assertTrue(ex.getMessage().contains(statementId));
    }

    /**
     * 本模块 MockMaker 是 SubclassByteBuddyMockMaker（见 src/test/resources/mockito-extensions），
     * mock 不了 final 的 {@link MappedStatement}，故用 MyBatis 自带 Builder 造真实实例。
     */
    private MappedStatement mappedStatement(String statementId) {
        Configuration configuration = new Configuration();
        SqlSource sqlSource = parameter -> new BoundSql(configuration, "SELECT 1", List.of(), parameter);
        return new MappedStatement.Builder(configuration, statementId, sqlSource, SqlCommandType.SELECT).build();
    }

    @Test
    void documentMapper_withoutContext_isRejected() {
        assertRejects(DocumentMapper.class, "selectById");
    }

    @Test
    void documentChunkMapper_withoutContext_isRejected() {
        assertRejects(DocumentChunkMapper.class, "selectList");
    }

    @Test
    void documentPipelineStateMapper_withoutContext_isRejected() {
        assertRejects(DocumentPipelineStateMapper.class, "selectById");
    }
}
