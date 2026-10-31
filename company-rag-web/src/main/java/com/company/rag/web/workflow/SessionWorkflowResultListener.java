package com.company.rag.web.workflow;

import com.company.rag.common.event.WorkflowCompletedEvent;
import com.company.rag.rag.service.RagSessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 审批终态 → 发起人会话回写。
 *
 * <p>AFTER_COMMIT：审批事务回滚不得留下「已完成」消息；发布点在 WorkflowApprovalService
 * 的 @Transactional 内，fallbackExecution=false 保证无事务上下文时不执行（防旁路路径双写时机错乱）。</p>
 * <p>回写失败只 warn：结果已在 workflow 侧落库，会话消息是尽力而为的 UX 补偿，
 * 绝不能把监听异常回灌成审批接口 500。</p>
 * <p>租户上下文：AFTER_COMMIT 仍在审批请求线程上执行，TenantContext 是审批人的（同租户），
 * RLS 可用；但 saveConversation 显式传 tenantId，不依赖 ThreadLocal 语义。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SessionWorkflowResultListener {

    private final RagSessionService ragSessionService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
    public void onWorkflowCompleted(WorkflowCompletedEvent event) {
        if (event.getOriginSessionId() == null || event.getTenantId() == null) {
            return;   // 非 Agent 发起（doc-publish-approval 等），静默跳过
        }
        try {
            String answer = event.getTerminalStatus() == WorkflowCompletedEvent.TerminalStatus.COMPLETED
                    ? "✅ 工作流「" + displayName(event) + "」已审批通过并执行完成。\n\n" + event.getOutputText()
                    : "❌ 工作流「" + displayName(event) + "」审批被拒绝。理由：" + event.getDecisionReason();
            ragSessionService.saveConversation(event.getTenantId(), event.getOriginSessionId(),
                    event.getOriginUserId(), "[系统通知] 工作流审批结果", answer,
                    "{\"workflowInstanceId\":" + event.getInstanceId() + "}",
                    0, 0, (int) Math.min(event.getLatencyMs(), Integer.MAX_VALUE));
            log.info("[workflow-callback] 审批结果已回写发起人会话 | instanceId={} | sessionId={}",
                    event.getInstanceId(), event.getOriginSessionId());
        } catch (Exception e) {
            log.warn("[workflow-callback] 回写会话失败（不影响审批结果） | instanceId={} | err={}",
                    event.getInstanceId(), e.toString());
        }
    }

    private static String displayName(WorkflowCompletedEvent event) {
        return event.getGraphName() != null ? event.getGraphName() : event.getGraphId();
    }
}
