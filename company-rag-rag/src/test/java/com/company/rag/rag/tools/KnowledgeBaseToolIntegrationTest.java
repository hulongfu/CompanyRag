package com.company.rag.rag.tools;

import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.mcp.client.McpClientRegistry;
import com.company.rag.rag.config.AgentToolConfig;
import com.company.rag.rag.config.AggregatedToolCallbackProvider;
import com.company.rag.rag.model.RagQuery;
import com.company.rag.rag.model.RagResult;
import com.company.rag.rag.service.RagSearchService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * KnowledgeBaseTool 集成测试
 * 验证工具是否正确注册到 ToolCallbackProvider（聚合提供者真实实现）。
 *
 * <p>说明：{@code AgentToolConfig#toolCallbackProvider} 通过
 * {@code @DependsOn("mcpClientAutoConfig")} 依赖 mcp-client 的自动配置，且需要
 * {@link AggregatedToolCallbackProvider}（依赖 AgentToolRegistry / McpClientRegistry / ToolApprovalService）。
 * 这些在生产由完整上下文提供，本测试用 {@link StubConfig} 补齐最小装配。
 * （原类以包级私有形式声明在 agent/service 目录下且缺少这些依赖，已规整并修复。）</p>
 */
@SpringBootTest(classes = {
        AgentToolConfig.class,
        KnowledgeBaseTool.class,
        AggregatedToolCallbackProvider.class
})
@Import(KnowledgeBaseToolIntegrationTest.StubConfig.class)
class KnowledgeBaseToolIntegrationTest {

    @MockBean
    private RagSearchService ragSearchService;

    @MockBean
    private ToolCallRecorder recorder;

    /** KnowledgeBaseTool 的 @Autowired 审计依赖，测试上下文需提供。 */
    @MockBean
    private AuditLogService auditLogService;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private ToolCallbackProvider toolCallbackProvider;

    /**
     * 最小装配：注册把 KnowledgeBaseTool 装入的工具注册表，及聚合提供者所需的协作 bean。
     */
    @TestConfiguration
    static class StubConfig {

        /** @DependsOn("mcpClientAutoConfig") 的占位 bean（生产由 mcp-client 自动配置提供）。 */
        @Bean(name = "mcpClientAutoConfig")
        Object mcpClientAutoConfig() {
            return new Object();
        }

        @Bean
        AgentToolRegistry agentToolRegistry(KnowledgeBaseTool knowledgeBaseTool) {
            return new AgentToolRegistry(List.of((AgentTool) knowledgeBaseTool));
        }

        @Bean
        McpClientRegistry mcpClientRegistry(AgentToolRegistry agentToolRegistry) {
            return new McpClientRegistry(agentToolRegistry);
        }

        @Bean
        ToolApprovalService toolApprovalService() {
            return mock(ToolApprovalService.class);
        }

        /** 聚合提供者新增依赖：审批域指标（退化分支 counter 的宿主，测试用独立注册表即可）。 */
        @Bean
        com.company.rag.agent.approve.ToolApprovalMetrics toolApprovalMetrics() {
            return new com.company.rag.agent.approve.ToolApprovalMetrics(
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        }

        /** 聚合提供者新增的协作 bean：HITL 挂起集合判定（默认关闭 → 空集合）。 */
        @Bean
        com.company.rag.agent.config.ApprovalProperties approvalProperties() {
            return new com.company.rag.agent.config.ApprovalProperties();
        }

        @Bean
        com.company.rag.agent.approve.AgentApprovalToolRegistry agentApprovalToolRegistry(
                AgentToolRegistry agentToolRegistry,
                ToolApprovalService toolApprovalService,
                com.company.rag.agent.config.ApprovalProperties approvalProperties) {
            return new com.company.rag.agent.approve.AgentApprovalToolRegistry(
                    agentToolRegistry, toolApprovalService, approvalProperties);
        }
    }

    @Test
    void shouldRegisterKnowledgeBaseTool() {
        // Given & When
        var tools = applicationContext.getBeansOfType(KnowledgeBaseTool.class);

        // Then
        assertTrue(tools.containsKey("knowledgeBaseTool"), "应该注册 knowledgeBaseTool");
    }

    @Test
    void shouldProvideToolCallbacks() {
        // Given & When
        var callbacks = toolCallbackProvider.getToolCallbacks();

        // Then
        assertNotNull(callbacks, "ToolCallbackProvider 应该提供工具回调");
        assertTrue(callbacks.length >= 1, "应该至少有 1 个工具回调");
    }

    @Test
    void shouldHaveSearchKnowledgeBaseTool() {
        // Given & When
        var callbacks = toolCallbackProvider.getToolCallbacks();

        // Then
        boolean hasKnowledgeBaseTool = false;
        String knowledgeBaseDescription = null;
        for (var callback : callbacks) {
            if (callback.getToolDefinition().name().equals("searchKnowledgeBase")) {
                hasKnowledgeBaseTool = true;
                knowledgeBaseDescription = callback.getToolDefinition().description();
                break;
            }
        }

        assertTrue(hasKnowledgeBaseTool, "应该注册 searchKnowledgeBase 工具");
        assertNotNull(knowledgeBaseDescription, "工具描述不应该为空");
        assertTrue(knowledgeBaseDescription.contains("知识库"), "工具描述应该包含'知识库'");
    }

    @Test
    void shouldReturnSuccessWhenRagSearchWorks() {
        // Given
        String question = "怎么申请测试环境？";
        RagResult mockResult = new RagResult();
        RagResult.ChunkResult chunk = new RagResult.ChunkResult();
        chunk.setContent("申请测试环境的流程...");
        chunk.setDocumentName("README.md");
        chunk.setFinalScore(0.95);
        chunk.setChunkIndex(0);
        mockResult.setChunks(List.of(chunk));
        mockResult.setAnswer("根据文档，申请测试环境需要...");

        when(ragSearchService.search(any(RagQuery.class))).thenReturn(mockResult);

        // When
        KnowledgeBaseTool tool = applicationContext.getBean(KnowledgeBaseTool.class);
        var result = tool.searchKnowledgeBase(question, 5);

        // Then
        assertTrue(result.isSuccess(), "应该返回成功");
        assertNotNull(result.getAnswer(), "答案不应该为空");
        assertEquals(1, result.getCitations().size(), "应该有 1 个引用");
    }
}
