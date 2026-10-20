package com.company.rag.mcp.client;

import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.mcp.model.McpToolDefinition;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本地 MCP 服务器集成测试
 * 测试连接：http://127.0.0.1:9001/mcp（文件读取 MCP Server）
 *
 * <p><b>前置条件</b>：需要外部已启动一个监听 127.0.0.1:9001 的 MCP Server（如 filesystem MCP Server）。
 * 该服务不由测试自身拉起，因此当端口不可达时本类整体 <b>skip</b>（{@link org.junit.jupiter.api.Assumptions}），
 * 保证 CI/全量构建的确定性；本地手动验证时先起服务再运行即可正常执行。</p>
 */
@Slf4j
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class LocalMcpServerIntegrationTest {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 9001;

    private HttpMcpClient mcpClient;
    private McpClientRegistry clientRegistry;
    private AgentToolRegistry agentToolRegistry;

    @BeforeAll
    void setUpAll() {
        Assumptions.assumeTrue(serverReachable(),
                "本地 MCP 服务器未启动（" + HOST + ":" + PORT + "），跳过该集成测试；"
                        + "手动验证请先启动 MCP Server 后重跑");

        log.info("开始测试连接本地 MCP 服务器：http://127.0.0.1:9001/mcp");
        
        // 创建 AgentToolRegistry
        agentToolRegistry = new AgentToolRegistry(List.of());
        
        // 创建 McpClientRegistry
        clientRegistry = new McpClientRegistry(agentToolRegistry);
        
        // 创建 MCP Client（连接本地服务器）
        mcpClient = new HttpMcpClient(
            "local-file",
            "http://127.0.0.1:9001/mcp",
            30000,
            Map.of() // 无认证头
        );
    }

    @AfterAll
    void tearDownAll() {
        if (mcpClient != null && mcpClient.isConnected()) {
            mcpClient.disconnect();
        }
    }

    @Test
    @DisplayName("测试连接本地 MCP 服务器")
    void testConnectToLocalMcpServer() {
        log.info("测试连接到本地 MCP 服务器");
        
        // 连接
        mcpClient.connect();
        assertTrue(mcpClient.isConnected(), "应该成功连接到本地 MCP 服务器");
        
        log.info("✓ 成功连接到本地 MCP 服务器");
    }

    @Test
    @DisplayName("测试获取工具列表")
    void testListTools() {
        log.info("测试获取工具列表");
        
        // 确保已连接
        if (!mcpClient.isConnected()) {
            mcpClient.connect();
        }
        
        // 获取工具列表
        List<McpToolDefinition> tools = mcpClient.listTools();
        
        // 验证结果
        assertNotNull(tools, "工具列表不应为 null");
        assertFalse(tools.isEmpty(), "工具列表不应为空");
        
        log.info("✓ 成功获取工具列表，工具数量：{}", tools.size());
        log.info("工具列表：");
        for (McpToolDefinition tool : tools) {
            log.info("  - {}: {}", tool.getName(), tool.getDescription());
        }
        
        // 验证工具名称
        assertTrue(tools.stream().anyMatch(t -> t.getName().contains("read") || t.getName().contains("file")), 
                "应该包含文件读取相关的工具");
    }

    @Test
    @DisplayName("测试注册到 AgentToolRegistry")
    void testRegisterToAgentToolRegistry() {
        log.info("测试注册到 AgentToolRegistry");
        
        // 确保已连接
        if (!mcpClient.isConnected()) {
            mcpClient.connect();
        }
        
        // 注册 Client
        clientRegistry.registerClient("local-file", mcpClient);
        
        // 等待工具注册完成
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        
        // 获取所有已注册的工具
        List<Map<String, Object>> allTools = agentToolRegistry.listTools();
        assertNotNull(allTools, "工具列表不应为 null");
        assertFalse(allTools.isEmpty(), "工具列表不应为空");
        
        log.info("✓ 成功注册到 AgentToolRegistry，工具数量：{}", allTools.size());
        log.info("所有工具：");
        for (Map<String, Object> toolMap : allTools) {
            log.info("  - {} (描述：{})", toolMap.get("name"), toolMap.get("description"));
        }
        
        // 验证工具名称前缀
        boolean hasPrefixedTool = allTools.stream()
                .anyMatch(t -> ((String) t.get("name")).startsWith("local-file_"));
        assertTrue(hasPrefixedTool, "工具名称应该以 'local-file_' 为前缀");
    }

    /** 探测本地 MCP 服务器端口是否可达（500ms 超时，避免拖慢构建）。 */
    private static boolean serverReachable() {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(HOST, PORT), 500);
            return true;
        } catch (Exception e) {
            log.info("本地 MCP 服务器探测失败：{}（将跳过本类测试）", e.getMessage());
            return false;
        }
    }
}
