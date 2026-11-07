package com.company.rag.mcp.client;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MCP Client 自动配置
 * 根据配置文件自动创建并注册 MCP Clients
 * 
 * 修复说明：
 * 1. 使用 @PostConstruct 在配置类自身初始化时立即初始化 MCP Clients
 * 2. 模块依赖关系：company-rag-mcp-client 不能被 company-rag-rag 依赖，
 *    所以不能在 @AutoConfigureBefore 中引用 AgentToolConfig
 * 
 * 注意：McpClientProperties 已有 @Component 注解，不需要 @EnableConfigurationProperties
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mcp", name = "enabled", havingValue = "true", matchIfMissing = true)
public class McpClientAutoConfig {
    
    private final McpClientProperties properties;
    private final McpClientRegistry registry;
    /**
     * MCP 初始化专用单线程执行器。
     * 启动期连不可达端点会耗满网络超时（实测两个客户端叠加 127 秒，占启动总时长 84%），
     * 而这些工具本就支持运行期由 McpHealthScheduler 重连、并经 McpToolRegistryChangedEvent
     * 补偿刷新到 Agent，故无需在 main 线程同步等待。
     */
    private ExecutorService mcpInitExecutor;
    
    /**
     * 在配置类实例化后异步初始化所有 MCP Clients
     * 注册成功/失败由 registry 的失败清单与自愈调度器负责，不阻塞应用启动
     */
    @PostConstruct
    public void init() {
        mcpInitExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "mcp-client-init");
            thread.setDaemon(true);
            return thread;
        });
        mcpInitExecutor.submit(this::initClients);
    }

    /**
     * 逐个创建并注册 MCP Clients（在 mcp-client-init 线程执行）
     */
    private void initClients() {
        log.info("开始初始化 MCP Clients...");
        log.info("【DEBUG】配置的 MCP Clients 数量：{}", properties.getClients().size());
        for (McpClientProperties.ClientConfig config : properties.getClients()) {
            log.info("【DEBUG】发现 MCP Client 配置：id={}, enabled={}, url={}", 
                config.getId(), config.isEnabled(), config.getUrl());
            if (!config.isEnabled()) {
                log.info("跳过禁用的 MCP Client: {}", config.getId());
                continue;
            }
            
            try {
                HttpMcpClient client = new HttpMcpClient(
                    config.getId(),
                    config.getUrl(),
                    config.getTimeout(),
                    config.getHeaders()
                );
                
                registry.registerClient(config.getId(), client);
                // registerClient 内部会吞掉连接异常并登记失败清单，故以其判断真实结果；
                // 否则端点不可达时也会打出"初始化成功"，与上一行的失败日志自相矛盾。
                if (registry.getFailedClients().contains(config.getId())) {
                    log.warn("MCP Client [{}] 初始化未成功，待调度器重连，URL: {}", config.getId(), config.getUrl());
                } else {
                    log.info("MCP Client [{}] 初始化成功，URL: {}", config.getId(), config.getUrl());
                }
            } catch (Exception e) {
                log.error("MCP Client [{}] 初始化失败，登记失败清单", config.getId(), e);
                registry.markFailed(config.getId());
            }
        }
        
        log.info("MCP Clients 初始化完成");
    }
    
    /**
     * 应用关闭时断开所有连接
     */
    @PreDestroy
    public void destroy() {
        log.info("正在关闭所有 MCP Clients...");
        if (mcpInitExecutor != null) {
            // 先停止初始化任务，避免与 disconnectAll 并发注册
            mcpInitExecutor.shutdownNow();
        }
        registry.disconnectAll();
    }
}
