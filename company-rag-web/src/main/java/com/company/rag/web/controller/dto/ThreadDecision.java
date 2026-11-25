package com.company.rag.web.controller.dto;

/**
 * 某一轮挂起（threadId）的整批决策视图，供前端轮询决策进度与判断能否续跑。
 *
 * <p>字段与 {@link DecideResult} 的对应关系：{@code threadId↔resumeThreadId}、
 * {@code approved↔approvedCount}、{@code rejected↔rejectedCount}。
 *
 * <p><b>{@code executed} 仅用于展示，不参与 resumeReady 判定</b>：续跑成功后整批单会从
 * APPROVED 转 EXECUTED，若把它算进「未决策」会让前端在续跑完成后误判为还没批完。
 *
 * <p>{@code resumeState} / {@code resumeAttempts} 取<b>最新一轮</b>（最大 {@code resume_epoch}）的值：
 * 整批单由抢占 SQL 按轮一起改写，出现不一致属异常数据；而同一 threadId 的历史轮次早已终结，
 * 取历史轮的值会让前端把「新一轮刚挂起」误判成「续跑多次失败」。
 *
 * <p>其余计数（{@code total}/{@code pending}/…）仍按整个 threadId 统计，保持列表展示口径不变。
 *
 * @param threadId       业务键
 * @param approvalMode   审批通道（GRAPH / SYNC）
 * @param total          审批单总数
 * @param pending        待决策数
 * @param approved       已批准数（含 EXECUTED）
 * @param rejected       已拒绝数（DB 词汇 DENIED）
 * @param executed       工具已真实执行完的单数（仅展示）
 * @param resumeState    续跑状态 NONE / RUNNING / DONE / FAILED
 * @param resumeAttempts 续跑尝试次数
 * @param resumeReady    是否可发起续跑（与 {@link DecideResult#resumeReady} 同源）
 * @param maxResumeAttempts 续跑重试上限，取服务端生效配置（{@code approval.max-resume-attempts}）。
 *                          必须下发：前端轮询靠它判断「续跑已耗尽、别再等了」，若前端自己硬编码，
 *                          运维改配置后两边判定就会分叉。
 */
public record ThreadDecision(
        String threadId,
        String approvalMode,
        int total,
        int pending,
        int approved,
        int rejected,
        int executed,
        String resumeState,
        int resumeAttempts,
        boolean resumeReady,
        int maxResumeAttempts) {
}
