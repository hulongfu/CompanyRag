package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;

import java.util.Map;

/**
 * 业务节点基类：负责在节点执行前后恢复/清理租户上下文。
 *
 * <p>图节点经 {@code AsyncNodeAction.node_async} 包装后可能在非请求线程执行，
 * 请求线程的 {@code TenantContext}（ThreadLocal）不会自动透传，因此必须由
 * {@code start} 时写入 state 的 {@link TenantContextSnapshot} 显式恢复，否则
 * MyBatis 的 search_path 与 RLS 的 app.tenant_id 都会落到默认 schema（R2 风险）。</p>
 */
public abstract class TenantAwareNodeAction implements NodeAction {

    @Override
    public final Map<String, Object> apply(OverAllState state) throws Exception {
        Object snapshotObj = state.data().get(WorkflowKeys.TENANT_CONTEXT);
        if (!(snapshotObj instanceof TenantContextSnapshot snapshot)) {
            // 缺失快照说明该实例不是经 WorkflowInstanceService.start 启动的，直接失败比静默走默认 schema 安全
            throw new IllegalStateException("missing tenant context snapshot in workflow state, node=" + nodeId());
        }
        // 节点可能运行在请求线程（graph 同步执行），此时须保存并还原调用方上下文，
        // 不能无条件 clear，否则 start 后续的建审批任务会丢失 schema（R2 风险）。
        Long previousTenantId = TenantContext.getTenantId();
        String previousSchema = TenantContext.getSchema();
        snapshot.apply();
        try {
            return doApply(state, snapshot);
        } finally {
            if (previousTenantId != null) {
                TenantContext.setTenantId(previousTenantId);
                if (previousSchema != null) {
                    TenantContext.setSchema(previousSchema);
                }
            } else {
                // 执行前本线程无租户上下文，说明运行在共享线程池的 worker 上，必须清理防串扰
                TenantContext.clear();
            }
        }
    }

    /** 在已恢复租户上下文的线程内执行真实业务动作。 */
    protected abstract Map<String, Object> doApply(OverAllState state, TenantContextSnapshot snapshot) throws Exception;
}
