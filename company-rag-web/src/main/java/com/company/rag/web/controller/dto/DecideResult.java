package com.company.rag.web.controller.dto;

/**
 * 整批决策结果。
 *
 * <p><b>字段命名与 {@link ThreadDecision} 的对应关系（同一语义两个名字，故显式声明等价）</b>：
 * {@code resumeThreadId↔threadId}、{@code approvedCount↔approved}、{@code rejectedCount↔rejected}。
 * {@code resumeThreadId} 加前缀是强调「调 resume 接口时原样回传」。
 *
 * <p>{@code resumeReady} 与 {@code ThreadDecision.resumeReady} 由同一个
 * {@code ToolApprovalService.isResumeReady(threadId)} 计算，禁止在本类构造处内联判定式——
 * 决策可能只覆盖部分单（校验会拦，但仍要兜底回查 DB）。
 *
 * @param resumeThreadId 续跑时原样回传的业务键
 * @param total          该 threadId 下审批单总数
 * @param approvedCount  已批准数（含续跑成功后的 EXECUTED）
 * @param rejectedCount  已拒绝数（DB 词汇 DENIED）
 * @param resumeReady    是否可发起续跑
 */
public record DecideResult(
        String resumeThreadId,
        int total,
        int approvedCount,
        int rejectedCount,
        boolean resumeReady) {
}
