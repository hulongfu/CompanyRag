package com.company.rag.workflow.service;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * §7-19：{@code resumeState} 的基座构造必须与 agent 侧 {@code ResumeInputs} 同源。
 *
 * <p><b>缺陷本体</b>：框架拿到调用方传入的 OverAllState 后，还会把 checkpoint 再合并一次
 * （{@code initializeFromResume} 内的 {@code initialState.input(checkpoint.getState())}）。
 * {@code AppendStrategy} 允许重复且不去重，所以<b>基座里预置过的 append 键会被追加两遍</b>，
 * 且翻倍结果写回 checkpoint、多次续跑持续累积——agent 侧 messages 翻倍正是同一成因。
 *
 * <p>本项目 JSON 图当前不声明 append 键（全为 Replace），线上暂不表现；但旧实现是「先把
 * checkpoint 全量塞进基座、再用图策略覆盖」，只要有人把某个键改成 append 就立刻复现。
 * 本类把这条约束前置钉死，而不是等出事再补。
 */
class WorkflowResumeStateTest {

    private CompiledGraph compiledGraph;
    private WorkflowInstanceService service;

    @BeforeEach
    void setUp() {
        compiledGraph = mock(CompiledGraph.class);
        service = new WorkflowInstanceService(mock(WorkflowGraphRegistry.class),
                mock(WorkflowInstanceMapper.class), mock(WorkflowApprovalTaskMapper.class),
                mock(WorkflowApprovalService.class));
    }

    /** append 键不得进基座：否则框架合并 checkpoint 后该键变成两份，并写回 checkpoint 持续累积。 */
    @Test
    void appendKeyFromCheckpointIsNotPreSeededIntoBaseData() {
        whenStrategies(Map.of(
                "messages", new AppendStrategy(),
                "documentId", new ReplaceStrategy()));

        OverAllState state = resumeState(
                Map.of("messages", List.of("第一段"), "documentId", 42L),
                Map.of("approved", true));

        assertThat(state.data()).doesNotContainKey("messages");
        // 策略本身必须原样保留，改成 replace 会让 HITL 的 RemoveByHash 标记消费不掉
        assertThat(state.keyStrategies().get("messages")).isInstanceOf(AppendStrategy.class);

        // 非 append 键必须留在基座：框架合并只处理已登记策略的键，未登记的键会被静默丢弃
        assertThat(state.data()).containsEntry("documentId", 42L);
        assertThat(state.data()).containsEntry("approved", true);
    }

    /** 无 append 键时（当前线上形态）checkpoint 内容必须全量进基座，否则 resume 后节点看到空状态。 */
    @Test
    void withoutAppendStrategyAllCheckpointKeysStayInBaseData() {
        whenStrategies(Map.of());

        OverAllState state = resumeState(
                Map.of("documentId", 42L, "tenantContext", "ctx"),
                Map.of("approved", false));

        assertThat(state.data())
                .containsEntry("documentId", 42L)
                .containsEntry("tenantContext", "ctx")
                .containsEntry("approved", false);
    }

    /** 未登记策略的键必须兜底 ReplaceStrategy，且图声明的策略不得被兜底覆盖。 */
    @Test
    void unregisteredKeysGetReplaceFallback_andGraphStrategyWins() {
        Map<String, KeyStrategy> graphStrategies = new HashMap<>();
        graphStrategies.put("messages", new AppendStrategy());
        whenStrategies(graphStrategies);

        OverAllState state = resumeState(Map.of("documentId", 42L), Map.of("approverId", 9L));

        assertThat(state.keyStrategies().get("documentId")).isInstanceOf(ReplaceStrategy.class);
        assertThat(state.keyStrategies().get("approverId")).isInstanceOf(ReplaceStrategy.class);
        assertThat(state.keyStrategies().get("messages")).isInstanceOf(AppendStrategy.class);
    }

    /** checkpoint 缺失（被清理/异常 resume）时不得抛异常，仍要带上 updates。 */
    @Test
    void missingCheckpointStillCarriesUpdates() {
        whenStrategies(Map.of());

        OverAllState state = ReflectionTestUtils.invokeMethod(service, "resumeState",
                compiledGraph, Optional.<Checkpoint>empty(), Map.of("approved", true));

        assertThat(state.data()).containsOnlyKeys("approved");
        assertThat(state.data()).containsEntry("approved", true);
    }

    private OverAllState resumeState(Map<String, Object> checkpointState, Map<String, Object> updates) {
        Checkpoint checkpoint = Checkpoint.builder()
                .id("cp-1")
                .nodeId("tpl_intro")
                .nextNodeId("gate_1")
                .state(new HashMap<>(checkpointState))
                .build();
        return ReflectionTestUtils.invokeMethod(service, "resumeState",
                compiledGraph, Optional.of(checkpoint), updates);
    }

    private void whenStrategies(Map<String, KeyStrategy> strategies) {
        when(compiledGraph.getKeyStrategyMap()).thenReturn(strategies);
    }
}
