package com.company.rag.web.controller.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 续跑请求体：只承载 {@code resumeThreadId} 一个字段。
 *
 * <p><b>为什么不接受其它字段</b>：租户取自 {@code X-Tenant-Id} 请求头、用户取自登录态，
 * 原始 query 取自审批单 {@code query_text}。若允许请求体携带租户/用户/query，等于信任客户端，
 * 既可伪造落库归属，也无法在用户刷新页面后恢复（前端此时已无从得知原始 query）。
 *
 * <p>{@code @NotBlank} 的触发前提是 {@code ChatController.resume()} 上的<b>参数级</b> {@code @Validated}。
 */
public record ResumeRequest(@NotBlank String resumeThreadId) {
}
