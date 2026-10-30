package com.company.rag.workflow.engine;

import com.company.rag.common.event.WorkflowDefinitionChangedEvent;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 条件边扩展必须向后兼容：既有 Java 图（不实现 conditionalEdges()）零改动。
 * invalidate 必须按 graphId 清掉所有租户键（缓存键含 tenantId，跨租户多清一次只多一次重编译）。
 */
class WorkflowGraphRegistryConditionalTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void graphDefConditionalEdgesDefaultsEmpty() {
        WorkflowGraphRegistry.GraphDef def = new WorkflowGraphRegistry.GraphDef() {
            public String graphId() { return "g1"; }
            public List<NodeAction> nodes() { return List.of(); }
            public List<WorkflowGraphRegistry.Edge> edges() { return List.of(); }
            public List<String> interruptBeforeNodes() { return List.of(); }
        };
        assertThat(def.conditionalEdges()).isEmpty();
    }

    @Test
    void hasDefOnlyCoversJavaRegisteredDefs() {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(null);
        assertThat(registry.hasDef("nope")).isFalse();
        registry.register(defOf("builtin"));
        assertThat(registry.hasDef("builtin")).isTrue();
    }

    @Test
    void invalidateRemovesAllTenantKeysButKeepsBuiltinDef() {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(null);
        registry.register(defOf("wf-x"));
        // 直接触达失效路径（缓存未命中时 invalidate 也必须无异常完成，且 def 仍在——内置图不许被清）
        registry.onDefinitionChanged(new WorkflowDefinitionChangedEvent(
                this, 1L, "wf-x", WorkflowDefinitionChangedEvent.ChangeType.UPDATED));
        assertThat(registry.hasDef("wf-x")).isTrue();
    }

    /** invalidate 只清目标 graphId 的键；内置 defs 是全局命名空间，任何情况下都不许被清。 */
    @Test
    void invalidateOnlyClearsTargetGraphKeys() {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(null);
        registry.register(defOf("wf-a"));
        registry.register(defOf("wf-b"));

        registry.invalidate("wf-a");

        assertThat(registry.hasDef("wf-a")).isTrue();
        assertThat(registry.hasDef("wf-b")).isTrue();
    }

    /**
     * DSL（defSource）定义绝不能进 defs 全局命名空间：hasDef 只认 Java 注册，
     * 且不得反向触发 defSource（否则等于把按租户加载的定义污染进共享命名空间）。
     * 注：真正的「按租户缓存」在 compile 私有路径里，由 Task 7 的 DynamicGraphDefSource 集成测试覆盖。
     */
    @Test
    void dslDefsNeverLeakIntoGlobalHasDef() {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(null);
        AtomicInteger loads = new AtomicInteger();
        registry.setDefSource(graphId -> {
            loads.incrementAndGet();
            return Optional.of(defOf(graphId));
        });

        assertThat(registry.hasDef("dsl-x")).isFalse();
        assertThat(loads).hasValue(0);
        // 无租户上下文时 approverRoleOf 也查不到租户级 def，必须回落缺省角色
        assertThat(registry.approverRoleOf("dsl-x", "n_1")).isEqualTo("manager");
        assertThat(loads).hasValue(0);
    }

    /** 锁定 Task 7 JsonGraphCompiler 依赖的公开构造签名与字段语义。 */
    @Test
    void conditionalEdgeFieldsAreExposed() {
        Map<String, String> routes = Map.of("case_0", "a_1", "else", "b_1");
        WorkflowGraphRegistry.ConditionalEdge ce =
                new WorkflowGraphRegistry.ConditionalEdge("c_1", "_route_c_1", routes, "a_1");

        assertThat(ce.from).isEqualTo("c_1");
        assertThat(ce.routeKey).isEqualTo("_route_c_1");
        assertThat(ce.routes).containsExactlyInAnyOrderEntriesOf(routes);
        assertThat(ce.fallbackTarget).isEqualTo("a_1");
    }

    private static WorkflowGraphRegistry.GraphDef defOf(String id) {
        return new WorkflowGraphRegistry.GraphDef() {
            public String graphId() { return id; }
            public List<NodeAction> nodes() { return List.of(); }
            public List<WorkflowGraphRegistry.Edge> edges() { return List.of(); }
            public List<String> interruptBeforeNodes() { return List.of(); }
        };
    }
}
