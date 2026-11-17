package com.company.rag.agent.stream;

/**
 * 单条待审批工具帧（项目自有类型，不外泄框架的 {@code ToolFeedback}）。
 *
 * <p>{@code redactedArguments} 由 {@link NodeOutputMapper#extractApproval} 内部脱敏后产出，
 * 是全链路唯一的脱敏出口；下游（执行器、SSE、前端）只消费脱敏值，不得回读框架原始参数。
 */
public record ApprovalFrame(String toolCallId, String toolName, String redactedArguments) {
}