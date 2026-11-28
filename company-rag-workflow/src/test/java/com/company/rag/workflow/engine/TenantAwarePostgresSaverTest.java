package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.db.TenantAwareDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R1 惰性构造约束在 §39 之后的真实语义。
 *
 * <p>§39 之前：{@code PostgresSaver(Builder)} 无条件走 {@code initTable -> getConnection}，
 * 所以「无租户上下文就构造」本身就会 fail-fast，原测试只需断言构造抛
 * {@link IllegalStateException}。§39 给覆写的 {@code initTable} 加了
 * {@code if (!dropTablesFirst && !createTables) return;}，而调用方一律传
 * {@code createTables(false)}（见 WorkflowGraphRegistry:193），于是构造期不再碰 DB ——
 * 原断言失去触发点，变成「期望抛异常但什么都没抛」的红。
 *
 * <p>红的是断言的<b>位置</b>，不是保证本身：租户红线由「构造期」挪到了「首次 DB IO」，
 * 下面三条分别钉住 §39 之后的三个可断言事实，缺一条就退化成「漏带租户也不报错」。
 */
class TenantAwarePostgresSaverTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    /**
     * §39 语义之一：{@code createTables(false)} 的构造不碰 DB，因此无租户上下文也能构造成功。
     * 判别力：把 {@code initTable} 里那条短路删掉，本例会因为重新走建表而抛 ISE 转红。
     */
    @Test
    void construct_without_tenant_context_does_not_touch_db() throws Exception {
        assertDoesNotThrow(() -> TenantAwarePostgresSaver.create(newBuilder(), newTenantDs()));
    }

    /**
     * R1 红线仍在此处：任何 DB IO 都经 {@code getConnection()}，缺 schema/tenantId 必须 fail-fast，
     * 绝不带着空租户去连库造成跨 schema 串写。
     * 判别力：摘掉 {@code TenantAwareDataSource.getConnection} 的 fail-fast，本例会拿到
     * （本该抛 UnsupportedOperationException 的）委托连接而转红。
     */
    @Test
    void getConnection_without_tenant_context_fail_fast() throws Exception {
        TenantAwarePostgresSaver saver = TenantAwarePostgresSaver.create(newBuilder(), newTenantDs());
        IllegalStateException e = assertThrows(IllegalStateException.class, saver::getConnection);
        assertTrue(e.getMessage().contains("tenant schema/tenantId required"),
                "应命中 TenantAwareDataSource 的租户红线，实际：" + e.getMessage());
    }

    /**
     * §39 语义之二：真要建表时（{@code ensureTablesForCurrentTenant} 传 createTables=true），
     * schema 名要在<b>拼进 DDL 文本之前</b>校验掉，缺上下文同样 fail-fast。
     * 判别力：把 {@code initTable} 里的 requireValidSchema 挪到取连接之后或删掉，本例转红。
     */
    @Test
    void initTable_with_create_tables_without_tenant_context_fail_fast() throws Exception {
        TenantAwarePostgresSaver saver = TenantAwarePostgresSaver.create(newBuilder(), newTenantDs());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> saver.initTable(false, true));
        assertTrue(e.getMessage().contains("tenant schema required"),
                "应命中 requireValidSchema 的校验，实际：" + e.getMessage());
    }

    /** 与 WorkflowGraphRegistry:191-193 完全同口径的 builder：createTables(false) */
    private static PostgresSaver.Builder newBuilder() {
        return (PostgresSaver.Builder) PostgresSaver.builder()
                .stateSerializer(new WorkflowStateSerializer())
                .createTables(false);
    }

    private static TenantAwareDataSource newTenantDs() {
        return new TenantAwareDataSource(new NullDelegate());
    }

    /** 委托 DataSource：永不真正连库，仅用于验证 fail-fast 路径不会漏到真实连接 */
    static class NullDelegate extends org.springframework.jdbc.datasource.AbstractDataSource {
        @Override
        public Connection getConnection() {
            throw new UnsupportedOperationException("delegate should not be called in fail-fast path");
        }

        @Override
        public Connection getConnection(String u, String p) {
            throw new UnsupportedOperationException();
        }
    }
}
