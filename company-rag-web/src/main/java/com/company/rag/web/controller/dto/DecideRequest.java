package com.company.rag.web.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;

/**
 * GRAPH 通道整批决策请求体。
 *
 * <p><b>必须整批提交</b>：框架 {@code validateFeedback} 要求每个待审批 tool_call 都匹配到反馈，
 * 缺一即重新挂起并重复落 PENDING 单，逐单审批会陷入「挂起→落单→挂起」死循环。故校验会拒绝任何
 * 未覆盖全部 PENDING 单的提交。
 *
 * <p>{@code threadId} 走 body 而非 {@code @PathVariable}：sessionId 前端可控，含 {@code /} 会被
 * Spring 路径截断、含 {@code .} 可能被后缀匹配截断，且会污染访问日志。
 *
 * @param threadId  业务键 {@code ag:{tenantId}:{UUID}}
 * @param decisions 整批决策项，须覆盖该 threadId 下全部 PENDING 单的 toolCallId
 */
public record DecideRequest(
        @NotBlank String threadId,
        @NotEmpty List<DecisionItem> decisions) {

    /**
     * 单条决策。
     *
     * @param toolCallId 框架侧 tool_call id，定位审批单
     * @param decision   API 词汇 {@code APPROVED} / {@code REJECTED}（服务端映射 DB 的 DENIED）
     * @param reason     拒绝原因（批准时忽略）
     */
    public record DecisionItem(
            @NotBlank String toolCallId,
            @NotBlank String decision,
            String reason) {
    }
}
