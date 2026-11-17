package com.company.rag.agent.stream;

import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import io.micrometer.context.ContextSnapshot;

/**
 * 流式任务的上下文快照：在**请求线程**捕获，在**池任务线程**恢复。
 *
 * <p>为什么需要它：{@code TenantContext} 与 {@code ToolCallRecorder} 都是 ThreadLocal，
 * 流式任务跑在独立线程池里，不显式传递就会丢租户上下文（跨租户风险）与工具调用记录。
 * 语义与 {@code RagAgentService#callAgentWithTimeout} 里的手动快照完全一致：
 * {@link ContextSnapshot} 负责 Observation span + MDC，五个租户字段是自定义 ThreadLocal，
 * ContextSnapshot 捕获不到，必须逐字段搬运。
 *
 * <p>只在 agent 模块内使用，不下沉到 common。
 */
public record TenantStreamContext(ContextSnapshot snapshot,
                                  String schema,
                                  Long tenantId,
                                  Long userId,
                                  String tenantCode,
                                  String sessionId) {

    /**
     * 在请求线程捕获当前线程的全部上下文。
     */
    public static TenantStreamContext captureNow() {
        return new TenantStreamContext(
                ContextSnapshot.captureAll(),
                TenantContext.getSchema(),
                TenantContext.getTenantId(),
                TenantContext.getUserId(),
                TenantContext.getTenantCode(),
                TenantContext.getSessionId());
    }

    /**
     * 用审批单反查重建的快照构造上下文（<b>resume 链路专用</b>）。
     *
     * <p>resume 请求线程上的 {@code TenantContext} 属于<b>审批操作人</b>，直接
     * {@link #captureNow()} 会让续跑的工具调用记录与落库对话归属到审批人而非原发起人。
     * 因此租户字段一律取自按 {@code requester_user_id} 重建的快照；只有
     * Observation/MDC 这类与业务归属无关的链路上下文仍从当前线程捕获。
     *
     * @param snapshot 由审批单重建的发起人快照，不得为 null
     * @return resume 链路使用的流式上下文
     */
    public static TenantStreamContext forResume(TenantContextSnapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("resume 链路必须提供发起人快照，拒绝用当前线程上下文兜底");
        }
        return new TenantStreamContext(
                ContextSnapshot.captureAll(),
                snapshot.getSchema(),
                snapshot.getTenantId(),
                snapshot.getUserId(),
                snapshot.getTenantCode(),
                snapshot.getSessionId());
    }
}
