package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;

/**
 * 业务节点黑盒：调用方实现 nodeId() + apply()，由 GraphCompiler 经 AsyncNodeAction.node_async 挂到 StateGraph。
 * 继承框架 {@code com.alibaba.cloud.ai.graph.action.NodeAction}（同步 apply），额外要求 nodeId()。
 * 注意：本接口与框架 NodeAction 同名，故 extends 处使用全限定名以避免同编译单元同名冲突。
 */
public interface NodeAction extends com.alibaba.cloud.ai.graph.action.NodeAction {

    /** 节点唯一 id，用于 StateGraph 路由与 interruptBefore 注册 */
    String nodeId();

    /** 默认桥接：框架 NodeAction.apply(OverAllState) -> 异步包装 */
    default AsyncNodeAction asAsync() {
        return AsyncNodeAction.node_async(this);
    }
}
