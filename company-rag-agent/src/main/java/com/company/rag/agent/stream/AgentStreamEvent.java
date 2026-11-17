package com.company.rag.agent.stream;

import com.company.rag.agent.service.AgentResult;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Agent 流式事件（SSE 帧的序列化载体）。
 *
 * <p>{@code result} 字段标记 {@link JsonIgnore}：轨迹数据只供服务端落库与评估使用，
 * 不外泄给前端，避免与 {@code rag_session} 落库内容形成两条可能不一致的出口。
 *
 * <p>审批相关三字段（{@code requestIds}/{@code frames}/{@code threadId}）只在
 * {@code APPROVAL_REQUIRED} 与 {@code SUSPENDED} 上出现，其余事件恒为 {@code null}，
 * 由 {@link JsonInclude.Include#NON_NULL} 从序列化结果中剔除。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentStreamEvent(
        AgentStreamEventType type,
        /** 增量文本；非文本事件为 null */
        String text,
        /** 仅 TOOL_START / TOOL_END */
        String toolName,
        /** 仅 TOOL_END；无法可靠测量时为 null，不编造数值 */
        Long durationMs,
        /** 仅 TOOL_END；无法可靠判定时为 null */
        String status,
        /** 仅 DONE：answer / toolContext / ragUsed，不参与序列化 */
        @JsonIgnore AgentResult result,
        /** 仅 APPROVAL_REQUIRED：审批单 id 列表，与 frames 同序等长 */
        List<String> requestIds,
        /** 仅 APPROVAL_REQUIRED：整批待审批帧（已脱敏） */
        List<ApprovalFrame> frames,
        /** APPROVAL_REQUIRED / SUSPENDED：决策与续跑的关联键 */
        String threadId
) {

    public static AgentStreamEvent answerDelta(String text) {
        return new AgentStreamEvent(AgentStreamEventType.ANSWER_DELTA, text, null, null, null, null,
                null, null, null);
    }

    public static AgentStreamEvent toolStart(String toolName) {
        return new AgentStreamEvent(AgentStreamEventType.TOOL_START, null, toolName, null, null, null,
                null, null, null);
    }

    public static AgentStreamEvent toolEnd(String toolName, Long durationMs, String status) {
        return new AgentStreamEvent(AgentStreamEventType.TOOL_END, null, toolName, durationMs, status, null,
                null, null, null);
    }

    public static AgentStreamEvent done(AgentResult result) {
        return new AgentStreamEvent(AgentStreamEventType.DONE, null, null, null, null, result,
                null, null, null);
    }

    public static AgentStreamEvent error(String message) {
        return new AgentStreamEvent(AgentStreamEventType.ERROR, message, null, null, null, null,
                null, null, null);
    }

    /**
     * 挂起待审批事件。
     *
     * <p>{@code NodeOutputMapper.map} 内产出时 {@code requestIds} 与 {@code threadId} 均留空
     * （该层不持有运行上下文）；落单后由执行器用真实值重建一条再发射。
     */
    public static AgentStreamEvent approvalRequired(List<String> requestIds,
                                                    List<ApprovalFrame> frames,
                                                    String threadId) {
        return new AgentStreamEvent(AgentStreamEventType.APPROVAL_REQUIRED, null, null, null, null, null,
                requestIds, frames, threadId);
    }

    /** 挂起收尾事件：不落库，前端据此转入决策轮询 */
    public static AgentStreamEvent suspended(String threadId) {
        return new AgentStreamEvent(AgentStreamEventType.SUSPENDED, null, null, null, null, null,
                null, null, threadId);
    }
}