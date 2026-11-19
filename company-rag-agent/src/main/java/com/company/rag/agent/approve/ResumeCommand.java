package com.company.rag.agent.approve;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * resume 链路的入参载体（Controller → Service）。
 *
 * <p>三个字段必须显式传入而不能在 Service 内就地取：<b>续跑可能跑在池线程，且鉴权要求
 * 「不依赖请求线程残留」</b>。若退回 {@code TenantContext} 取值，Controller 的 {@code finally}
 * 已经 clear，取到的是空；若从 {@code SecurityContextHolder} 取，拿到的又是审批操作人而非原发起人。
 */
public record ResumeCommand(String threadId,
                            Long headerTenantId,
                            Long currentUserId,
                            AtomicBoolean cancelled) {
}
