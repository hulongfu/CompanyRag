package com.company.rag.rag.config;

import com.company.rag.agent.tool.TenantToolCallbackProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.List;

/** agent 模块 TenantToolCallbackProvider 的 rag 实现：转调聚合 provider，保持 agent 不依赖 rag（R1） */
@Component
@RequiredArgsConstructor
public class RagTenantToolCallbackProvider implements TenantToolCallbackProvider {

    private final AggregatedToolCallbackProvider aggregatedToolCallbackProvider;

    @Override
    public List<ToolCallback> tenantCallbacks() {
        return aggregatedToolCallbackProvider.tenantCallbacksForCurrentTenant();
    }
}
