package com.company.rag.agent.approve;

import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ToolCallIdInjectingInterceptor} 的契约测试。
 *
 * <p>它决定了审批兜底门能否拿到「本次是哪一次 tool_call」，因此必须断言：
 * id 真的进了下游 context、原有 context 不被丢弃、不污染调用方持有的 map，
 * 以及 id 缺失时原样透传（不得吞掉调用）。
 */
class ToolCallIdInjectingInterceptorTest {

    private final ToolCallIdInjectingInterceptor interceptor = new ToolCallIdInjectingInterceptor();

    /** 捕获真正传给 handler 的 request，并回一个固定结果 */
    private ToolCallRequest capture(ToolCallRequest request) {
        ToolCallRequest[] captured = new ToolCallRequest[1];
        ToolCallHandler handler = req -> {
            captured[0] = req;
            return ToolCallResponse.of(req.getToolCallId(), req.getToolName(), "ok");
        };
        assertThat(interceptor.interceptToolCall(request, handler).getResult()).isEqualTo("ok");
        return captured[0];
    }

    @Test
    void injectsToolCallIdIntoDownstreamContextKeepingExistingEntries() {
        // 正常：注入本次 id，且框架已放的键必须保留（下游工具依赖它们取状态）
        Map<String, Object> origin = new HashMap<>();
        origin.put("existingKey", "existingValue");
        ToolCallRequest request = ToolCallRequest.builder()
                .toolName("deployService")
                .toolCallId("call-77")
                .arguments("{}")
                .context(origin)
                .build();

        ToolCallRequest enriched = capture(request);

        assertThat(enriched.getContext())
                .containsEntry(ToolCallIdInjectingInterceptor.TOOL_CALL_ID_METADATA_KEY, "call-77")
                .containsEntry("existingKey", "existingValue");
        assertThat(enriched.getToolCallId()).isEqualTo("call-77");
        assertThat(enriched.getToolName()).isEqualTo("deployService");
        // 必须复制一份：不能把注入的键写回调用方的 map，否则会跨调用残留
        assertThat(origin).doesNotContainKey(ToolCallIdInjectingInterceptor.TOOL_CALL_ID_METADATA_KEY);
    }

    @Test
    void passesRequestThroughWhenToolCallIdMissing() {
        // 异常：拿不到 id 时原样透传，不得因为缺 id 就中断工具调用
        ToolCallRequest request = ToolCallRequest.builder()
                .toolName("deployService")
                .arguments("{}")
                .build();

        ToolCallRequest enriched = capture(request);

        assertThat(enriched).isSameAs(request);
        assertThat(enriched.getContext() == null
                || !enriched.getContext().containsKey(ToolCallIdInjectingInterceptor.TOOL_CALL_ID_METADATA_KEY))
                .isTrue();
    }

    @Test
    void passesRequestThroughWhenToolCallIdBlank() {
        // 边界：空串/空白等同缺失，避免下游把空串当合法 id 做相等比对
        ToolCallRequest request = ToolCallRequest.builder()
                .toolName("deployService")
                .toolCallId("   ")
                .arguments("{}")
                .build();

        assertThat(capture(request)).isSameAs(request);
    }

    @Test
    void nameIsStableForInterceptorDiagnostics() {
        assertThat(interceptor.getName()).isEqualTo("toolCallIdInjectingInterceptor");
    }
}
