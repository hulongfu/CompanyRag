package com.company.rag.agent.tool;

import org.springframework.ai.tool.ToolCallback;
import java.util.List;

/** 租户工具 → Spring AI ToolCallback 的转换入口（实现落 rag，复用 AggregatedToolCallbackProvider 的回调包装） */
public interface TenantToolCallbackProvider {

    /** 共享工具之外的租户专属回调（含审批门与审计包装，与共享工具同一条 doCall 通道） */
    List<ToolCallback> tenantCallbacks();
}
