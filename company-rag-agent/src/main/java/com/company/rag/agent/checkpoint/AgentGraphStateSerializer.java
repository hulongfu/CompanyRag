package com.company.rag.agent.checkpoint;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.JacksonStateSerializer;

/**
 * agent 侧 checkpoint 序列化器，与 workflow 侧 {@code WorkflowStateSerializer} 同口径。
 *
 * <p>为什么要子类：{@code JacksonStateSerializer} 的构造器是 {@code protected} 且需要
 * {@code AgentStateFactory}，不同包无法直接实例化；子类可在本地包用 {@code super(factory)}
 * 调用（protected 构造器对子类跨包可见）。
 *
 * <p>为什么不与 workflow 共用一份：本类 import {@code OverAllState} / {@code JacksonStateSerializer}，
 * 下沉到 tenant 模块会让 tenant 依赖 graph-core，破坏「tenant 零 graph 依赖」硬边界，
 * 故两侧各留一份、表结构与序列化口径保持一致。
 */
public class AgentGraphStateSerializer extends JacksonStateSerializer {

    public AgentGraphStateSerializer() {
        super((java.util.Map<String, Object> m) -> new OverAllState(m));
    }
}