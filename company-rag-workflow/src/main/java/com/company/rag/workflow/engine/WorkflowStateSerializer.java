package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.JacksonStateSerializer;

/**
 * JacksonStateSerializer 构造器为 protected（需 AgentStateFactory），且位于 graph-core 包内，
 * 不同包无法直接 new。本子类在本地包用 super(factory) 调用（protected 构造器对子类跨包可见）。
 * AgentStateFactory&lt;OverAllState&gt; = Function&lt;Map,OverAllState&gt;，OverAllState 有 public 构造 OverAllState(Map)。
 */
public class WorkflowStateSerializer extends JacksonStateSerializer {

    public WorkflowStateSerializer() {
        super((java.util.Map<String, Object> m) -> new OverAllState(m));
    }
}
