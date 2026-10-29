package com.company.rag.workflow.dsl;

import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.TenantAwareNodeAction;

import java.util.Map;
import java.util.function.Function;

/**
 * handler 编译期上下文：变量解析器 + 租户包装入口。
 * wrap() 是强制通道——handler 只需实现纯逻辑，租户快照恢复/清理由基类统一负责，
 * 避免每个 handler 重复实现快照逻辑（R2 风险集中管控）。
 */
public record HandlerContext(VariableResolver resolver) {

    /** 把「纯逻辑函数」包装成带租户上下文的图节点动作 */
    public NodeAction wrap(NodeSpec spec, Function<Map<String, Object>, Map<String, Object>> logic) {
        VariableResolver r = resolver;
        return new TenantAwareNodeAction() {
            @Override
            public String nodeId() {
                return spec.id();
            }

            @Override
            protected Map<String, Object> doApply(com.alibaba.cloud.ai.graph.OverAllState state,
                                                  com.company.rag.tenant.context.TenantContextSnapshot snapshot) {
                return logic.apply(state.data());
            }
        };
    }
}
