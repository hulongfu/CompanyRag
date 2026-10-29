package com.company.rag.common.event;

import lombok.Getter;

/**
 * 工作流跑到终态（审批通过或拒绝后 resume 完成）事件。
 *
 * <p>workflow 不依赖 rag，经本事件解耦，由 web 侧监听器把结果追加进发起人会话。
 * terminalStatus 取自<b>审批判决</b>而非实例状态——引擎与实例状态不区分通过/拒绝
 * （reject 同样 resume、同样置 COMPLETED）。origin* 两字段来自启动时落库的发起人身份，
 * 审批人请求的 TenantContext 里没有发起人信息。</p>
 */
@Getter
public class WorkflowCompletedEvent extends org.springframework.context.ApplicationEvent {

    public enum TerminalStatus { COMPLETED, REJECTED }

    private final Long instanceId;
    private final String graphId;
    /** 定义名，定义可能已被删除，允许 null（监听器回落 graphId） */
    private final String graphName;
    private final Long tenantId;
    /** 发起人会话；非 Agent 发起（如 doc-publish-approval）为 null，监听器直接跳过 */
    private final String originSessionId;
    private final Long originUserId;
    private final TerminalStatus terminalStatus;
    /** COMPLETED 时为 __final_output__；REJECTED 时为 null */
    private final String outputText;
    /** REJECTED 时的审批理由 */
    private final String decisionReason;
    private final long latencyMs;

    public WorkflowCompletedEvent(Object source, Long instanceId, String graphId, String graphName,
                                  Long tenantId, String originSessionId, Long originUserId,
                                  TerminalStatus terminalStatus, String outputText,
                                  String decisionReason, long latencyMs) {
        super(source);
        this.instanceId = instanceId;
        this.graphId = graphId;
        this.graphName = graphName;
        this.tenantId = tenantId;
        this.originSessionId = originSessionId;
        this.originUserId = originUserId;
        this.terminalStatus = terminalStatus;
        this.outputText = outputText;
        this.decisionReason = decisionReason;
        this.latencyMs = latencyMs;
    }
}
