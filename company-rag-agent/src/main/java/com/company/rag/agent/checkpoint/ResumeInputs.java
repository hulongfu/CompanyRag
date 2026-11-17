package com.company.rag.agent.checkpoint;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * resume 链路的 state 重建载体。
 *
 * <p>职责边界：只负责把 checkpoint 与本轮显式 updates 合并成一个可直接喂给
 * {@code streamFromInitialNode} 的 {@link OverAllState}。<b>不读 saver、不碰 graph 实例</b>——
 * checkpoint 由 {@code StreamingAgentExecutor.graphStream} 用 {@code saver.get(rc)} 取好后传入，
 * 全链路只读一次，避免出现「两处构造 state」。
 *
 * <p>本类不含任何落库字段：落库元数据（query/sessionId/发起人）全部走
 * {@code ResumeStream}，与 state 重建解耦。
 */
public record ResumeInputs(Map<String, Object> resumeUpdates) {

    /** graph 内部的执行 id 键：观测组件靠它关联一次 graph 运行，缺失会静默跳过整条观测。 */
    private static final String EXECUTION_ID_KEY = "_graph_execution_id_";

    /**
     * 合并 checkpoint state 与本轮 updates，构造可续跑的 state。
     *
     * <p>三条不可偏离的约束：
     * <ol>
     *   <li><b>策略表原样复制</b>：不得把 {@code AppendStrategy} 改写成 {@code ReplaceStrategy}。
     *       HITL 钩子会往 messages 追加 {@code RemoveByHash} 标记，靠 append 语义在合并时消费掉，
     *       改成 replace 后标记残留，下一轮 {@code makeModelToTools} 强转 {@code Message} 直接抛
     *       {@code ClassCastException}。</li>
     *   <li><b>基座必须为空</b>：只有空基座下 {@code input(checkpointState)} 的 append 才等价于整体写入，
     *       不会把 messages 翻倍。</li>
     *   <li><b>全量登记策略</b>：{@code input()} 只合并已登记键，漏登记会被静默丢弃（messages 丢失）。</li>
     * </ol>
     *
     * @param checkpoint      {@code saver.get(rc)} 取到的最近 checkpoint
     * @param graphStrategies {@code graph.getKeyStrategyMap()}，调用方从 CompiledGraph 取
     * @return 可直接传给 {@code streamFromInitialNode} 的 state
     */
    public OverAllState rebuild(Checkpoint checkpoint, Map<String, KeyStrategy> graphStrategies) {
        // 起点数据 = checkpoint state + 本轮显式 updates，后者覆盖前者
        Map<String, Object> data = new LinkedHashMap<>(checkpoint.getState());
        if (resumeUpdates != null) {
            data.putAll(resumeUpdates);
        }

        Map<String, KeyStrategy> strategies = new HashMap<>(graphStrategies);

        // streamFromInitialNode 跳过 stateCreate，不会注入该键；首次链路已注入并随 checkpoint 持久化，
        // 故此处的复用是期望行为（同一次 graph 执行的暂停与继续），仅旧 checkpoint 缺键时才新生成。
        if (data.get(EXECUTION_ID_KEY) == null) {
            data.put(EXECUTION_ID_KEY, UUID.randomUUID().toString());
        }
        strategies.put(EXECUTION_ID_KEY, new ReplaceStrategy());

        return new OverAllState(data).registerKeyAndStrategy(strategies);
    }
}