package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.engine.TenantAwareNodeAction;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 审批门节点：自身不做业务动作，仅作为 {@code interruptBefore} 的挂起占位。
 *
 * <p>图在该节点<b>之前</b>中断并落 checkpoint，审批人决策后由 resume 注入 {@code approved}
 * 再真正执行本节点（因此这里返回空增量即可）。</p>
 */
@Component
public class DocPublishGateNode extends TenantAwareNodeAction {

    @Override
    public String nodeId() {
        return DocPublishNodes.GATE;
    }

    @Override
    protected Map<String, Object> doApply(OverAllState state, TenantContextSnapshot snapshot) {
        return Map.of();
    }
}
