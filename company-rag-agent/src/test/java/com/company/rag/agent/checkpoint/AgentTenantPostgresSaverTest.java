package com.company.rag.agent.checkpoint;

import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.db.TenantAwareDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * agent 侧 checkpoint saver 的租户 fail-fast 契约（§50，平移 §49.2 的三条）。
 *
 * <p>本类与 workflow 侧 {@code TenantAwarePostgresSaverTest} 同构：
 * {@code AgentTenantPostgresSaver.initTable} 有<b>逐字相同</b>的
 * {@code if (!dropTablesFirst && !createTables) return;} 短路与 {@code requireValidSchema}，
 * §39 那次改动同时让两侧的「构造期 fail-fast」断言失去触发点，因此钉住的事实也应当一致。
 *
 * <p>§39 之后「无租户上下文」的真实语义：构造期被 {@code createTables(false)} 短路，不碰 DB；
 * 红线挪到首次 DB IO —— {@code getConnection()} 与真正建表的 {@code initTable(false, true)}。
 * 三条测试各钉一条，缺一条就退化成「漏带租户也不报错」。
 *
 * <p>刻意<b>不</b>经 {@code AgentFactory.createTenantSaver()} 断言：那段被
 * {@code catch (Exception e)} 包成「构建租户 checkpoint saver 失败」，原文消息会被覆盖，
 * 测不到红线本身（AgentFactory:229-232）。
 *
 * <p>本类必须与被测类同包：{@code initTable} 是 {@code protected}。
 */
class AgentTenantPostgresSaverTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    /**
     * §39 语义之一：{@code createTables(false)} 的构造不碰 DB，因此无租户上下文也能构造成功。
     * 判别力：把 {@code initTable} 里那条短路删掉，本例会因为重新走建表而抛 ISE 转红。
     */
    @Test
    void construct_without_tenant_context_does_not_touch_db() {
        assertDoesNotThrow(() -> AgentTenantPostgresSaver.create(newBuilder(), newTenantDs()));
    }

    /**
     * R1 红线仍在此处：任何 DB IO 都经 {@code getConnection()}，缺 schema/tenantId 必须 fail-fast，
     * 绝不带着空租户去连库造成跨 schema 串写。
     * 判别力：摘掉 {@code TenantAwareDataSource.getConnection} 的租户红线，本例会退化到第二段
     * 防注入校验的 {@code Pattern.matcher(null)}，以 NPE 形态转红而非租户错误（见 §49.3 归因更正）。
     */
    @Test
    void getConnection_without_tenant_context_fail_fast() throws Exception {
        AgentTenantPostgresSaver saver = AgentTenantPostgresSaver.create(newBuilder(), newTenantDs());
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
        AgentTenantPostgresSaver saver = AgentTenantPostgresSaver.create(newBuilder(), newTenantDs());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> saver.initTable(false, true));
        assertTrue(e.getMessage().contains("tenant schema required"),
                "应命中 requireValidSchema 的校验，实际：" + e.getMessage());
    }

    /** 与 AgentFactory:221-224 完全同口径的 builder：createTables(false) */
    private static PostgresSaver.Builder newBuilder() {
        return (PostgresSaver.Builder) PostgresSaver.builder()
                .stateSerializer(new AgentGraphStateSerializer())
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
