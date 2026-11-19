package com.company.rag.agent.approve;

import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.tenant.context.TenantContextSnapshot;
import reactor.core.publisher.Flux;

/**
 * resume 链路的返回值：SSE 事件流 + 落库所需的全部元数据。
 *
 * <p>为什么不能只返回 {@code Flux<AgentStreamEvent>}：agent 模块不能反向依赖 web 模块的
 * {@code ChatController.persistAndEvaluateStreamResult(...)}，而落库要用的
 * {@code queryText}/{@code sessionId}/{@code requesterUserId}/{@code snapshot} 只有 agent 侧
 * 查审批单与租户表才拿得到。故一次性带出，Controller 只负责「订阅 + 落库」。
 *
 * <p>{@code cancelled} 不在此列：它是 Controller 构造、经 {@link ResumeCommand} 传入的<b>入参</b>，
 * Controller 用同一个对象挂 {@code doOnCancel}，Service 只透传给执行器。
 */
public record ResumeStream(Flux<AgentStreamEvent> events,
                           String queryText,
                           TenantContextSnapshot snapshot,
                           Long requesterUserId,
                           String sessionId) {
}
