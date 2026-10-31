package com.company.rag.workflow.engine;

import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowGraphRegistryTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    /** 未编译前缓存为空、saver 未绑定 */
    @Test
    void cache_empty_before_compile() {
        WorkflowGraphRegistry reg = new WorkflowGraphRegistry(new NullDelegate());
        reg.register(dummyDef());
        assertEquals(0, reg.cachedGraphCount());
        assertNull(reg.getSaver("demo"));
    }

    /**
     * R1 约束：无租户上下文时编译（构造 TenantAwarePostgresSaver -> initTable -> getConnection）
     * 必须 fail-fast（IllegalStateException），且不应把失败结果缓存进单例 map。
     */
    @Test
    void compile_without_tenant_context_fail_fast_and_not_cached() {
        WorkflowGraphRegistry reg = new WorkflowGraphRegistry(new NullDelegate());
        reg.register(dummyDef());
        TenantContext.clear();
        assertThrows(IllegalStateException.class, () -> reg.getOrCompile("demo"));
        // 失败的编译不应污染单例缓存
        assertEquals(0, reg.cachedGraphCount());
        assertNull(reg.getSaver("demo"));
    }

    private WorkflowGraphRegistry.GraphDef dummyDef() {
        return new WorkflowGraphRegistry.GraphDef() {
            @Override
            public String graphId() {
                return "demo";
            }

            @Override
            public List<NodeAction> nodes() {
                return List.of(simpleNode("start"), simpleNode("gateA"));
            }

            @Override
            public List<WorkflowGraphRegistry.Edge> edges() {
                return List.of(new WorkflowGraphRegistry.Edge("start", "gateA"),
                        new WorkflowGraphRegistry.Edge("gateA", com.alibaba.cloud.ai.graph.StateGraph.END));
            }

            @Override
            public List<String> interruptBeforeNodes() {
                return List.of("gateA");
            }
        };
    }

    private NodeAction simpleNode(String id) {
        return new NodeAction() {
            @Override
            public String nodeId() {
                return id;
            }

            @Override
            public java.util.Map<String, Object> apply(com.alibaba.cloud.ai.graph.OverAllState s) {
                return s.data();
            }
        };
    }

    /** 仅用于占位 DataSource：编译会在无租户上下文时 fail-fast，不会真正连库 */
    static class NullDelegate extends org.springframework.jdbc.datasource.AbstractDataSource {
        @Override
        public java.sql.Connection getConnection() {
            throw new UnsupportedOperationException("delegate should not be called in fail-fast path");
        }

        @Override
        public java.sql.Connection getConnection(String u, String p) {
            throw new UnsupportedOperationException();
        }
    }
}
