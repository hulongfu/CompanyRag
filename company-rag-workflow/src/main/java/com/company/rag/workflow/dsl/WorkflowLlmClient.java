package com.company.rag.workflow.dsl;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * llm 节点专用的最小 LLM 客户端。
 *
 * <p>用 {@link ObjectProvider} 延迟获取 {@link ChatModel}：workflow 模块不引入任何模型
 * starter，模型 Bean 由 bootstrap 装配；缺模型时返回提示文本而不是启动失败
 * （llm 节点失败不该拖垮整个应用启动）。</p>
 *
 * <p>熔断降级返回文本而非抛穿：工作流实例不该被上游抖动打死，
 * 降级文本会进入 {@code <nodeId>_output}，下游 condition 可判。</p>
 */
@Slf4j
@Component
public class WorkflowLlmClient {

    private final ObjectProvider<ChatModel> chatModelProvider;

    public WorkflowLlmClient(ObjectProvider<ChatModel> chatModelProvider) {
        this.chatModelProvider = chatModelProvider;
    }

    @CircuitBreaker(name = "workflow-llm", fallbackMethod = "llmFallback")
    public String chat(String systemPrompt, String userPrompt) {
        ChatModel model = chatModelProvider.getIfAvailable();
        if (model == null) {
            return "LLM 服务未配置";
        }
        return ChatClient.create(model).prompt()
                .system(systemPrompt == null || systemPrompt.isBlank() ? "你是工作流执行助手。" : systemPrompt)
                .user(userPrompt)
                .call().content();
    }

    @SuppressWarnings("unused")
    private String llmFallback(String systemPrompt, String userPrompt, Throwable t) {
        log.warn("[workflow-llm] 熔断/异常降级 | err={}", t.toString());
        return "LLM 服务暂不可用，请稍后重试";
    }
}
