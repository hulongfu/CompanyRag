package com.company.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 审批门配置（全局开关，非 per-tool）。
 * <p>
 * enabled 为总开关：默认关闭时全部工具直接执行、不走审批门，保证向后兼容。
 */
@Data
@Component
@ConfigurationProperties(prefix = "agent.approval")
public class ApprovalProperties {

    /** 总开关：默认关闭。关闭时全部工具直接执行、不走审批门。 */
    private boolean enabled = false;

    /** 同步等待人工审批的上限（秒）。默认 300，与 Agent 整体 5 分钟超时对齐；超时自动转 DENIED。 */
    private long timeoutSeconds = 300;

    /**
     * 等待期间的兜底轮询间隔（毫秒）。同实例由 approve/deny 的 latch 唤醒，本间隔只在
     * 跨实例审批（latch 不在本实例）时生效，故放宽到 2s 以压低 DB 负载。
     */
    private long pollIntervalMs = 2000;

    /** 高危工具兜底集（逗号分隔工具名）：即使 requiresApproval=false 也强制审批。 */
    private String highRiskTools = "execute";
}