package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

class TenantAwarePostgresSaverTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    /**
     * 验证惰性构造约束：无租户上下文构造 TenantAwarePostgresSaver 时，
     * PostgresSaver(Builder) 无条件调 initTable -> getConnection -> TenantAwareDataSource.getConnection
     * 因 schema/tenantId 为空而 fail-fast（IllegalStateException）。
     */
    @Test
    void construct_without_tenant_context_fail_fast() {
        TenantAwareDataSource tds = new TenantAwareDataSource(new NullDelegate());
        PostgresSaver.Builder b = (PostgresSaver.Builder) PostgresSaver.builder()
                .stateSerializer(new WorkflowStateSerializer())
                .createTables(false);
        assertThrows(IllegalStateException.class, () -> TenantAwarePostgresSaver.create(b, tds));
    }

    /** 委托 DataSource：永不真正连库，仅用于验证占位构造语义 */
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
