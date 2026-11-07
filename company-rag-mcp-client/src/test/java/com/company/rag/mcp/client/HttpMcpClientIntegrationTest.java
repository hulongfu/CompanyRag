package com.company.rag.mcp.client;

import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.mcp.model.McpToolDefinition;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * HttpMcpClient 集成测试
 * 使用 WireMock 模拟外部 MCP Server
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class HttpMcpClientIntegrationTest {
    
    private WireMockServer wireMockServer;
    private HttpMcpClient mcpClient;
    private McpClientRegistry clientRegistry;
    private AgentToolRegistry agentToolRegistry;
    
    @BeforeAll
    void setUpAll() {
        // 启动 WireMock 服务器
        wireMockServer = new WireMockServer(8089);
        wireMockServer.start();
        // 静态 DSL（stubFor/verify）默认指向 localhost:8080，必须显式指向本实例端口，
        // 否则会连到未监听的 8080 抛 HttpHostConnectException。
        WireMock.configureFor("localhost", 8089);
        
        // 创建 AgentToolRegistry
        agentToolRegistry = new AgentToolRegistry(List.of());
        
        // 创建 McpClientRegistry
        clientRegistry = new McpClientRegistry(agentToolRegistry);
        
        // 创建 MCP Client
        mcpClient = new HttpMcpClient(
            "test-client",
            "http://localhost:8089/mcp",
            30000,
            Map.of("Authorization", "Bearer test-token")
        );
    }
    
    @AfterAll
    void tearDownAll() {
        if (wireMockServer != null) {
            wireMockServer.stop();
        }
    }
    
    @BeforeEach
    void setUp() {
        wireMockServer.resetAll();
    }
    
    @Test
    @DisplayName("测试连接和断开连接")
    void testConnectAndDisconnect() {
        // 连接需要真实完成 initialize 握手，因此必须打桩；此前无桩也能"连接成功"，正是谎报成功的假绿
        stubFor(post(urlEqualTo("/mcp"))
                .withRequestBody(containing("\"method\":\"initialize\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .withBody("{\"jsonrpc\":\"2.0\",\"id\":\"init-1\",\"result\":{\"protocolVersion\":\"2024-11-05\"}}")));

        // 测试连接
        mcpClient.connect();
        assertTrue(mcpClient.isConnected(), "应该已连接");
        
        // 测试断开
        mcpClient.disconnect();
        assertFalse(mcpClient.isConnected(), "应该已断开");
    }

    @Test
    @DisplayName("端点不可达时 connect 应失败而非谎报连接成功")
    void testConnectFailsOnUnreachableEndpoint() {
        // 未监听的本地端口会立刻拒绝连接，用于验证握手失败必须上抛且保持未连接态
        HttpMcpClient unreachableClient = new HttpMcpClient(
                "unreachable-client",
                "http://localhost:8088/mcp",
                2000,
                Map.of()
        );

        assertThrows(IllegalStateException.class, unreachableClient::connect,
                "握手失败必须抛出，否则上层失败清单与状态快照会失真");
        assertFalse(unreachableClient.isConnected(), "握手失败后不得处于已连接态");
    }

    @Test
    @DisplayName("timeout 必须真正约束请求耗时")
    void testTimeoutIsEnforced() {
        // 对端 5 秒才响应，而 timeout 配 1 秒：若 timeout 未生效，本用例会实打实等满 5 秒。
        // 这是回归护栏——历史上 timeout 只被赋值给字段从未使用，不可达端点只能等操作系统 TCP 超时。
        stubFor(post(urlEqualTo("/mcp"))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withFixedDelay(5000)
                        .withStatus(200)
                        .withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .withBody("{\"jsonrpc\":\"2.0\",\"id\":\"t-1\",\"result\":[]}")));

        HttpMcpClient shortTimeoutClient = new HttpMcpClient(
                "timeout-client",
                "http://localhost:8089/mcp",
                1000,
                Map.of()
        );

        long startNanos = System.nanoTime();
        assertThrows(RuntimeException.class, shortTimeoutClient::listTools, "超时必须中断请求");
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;

        assertTrue(elapsedMillis < 3000,
                "请求应被 1 秒 timeout 中断，实际耗时 " + elapsedMillis + "ms");
    }
    
    @Test
    @DisplayName("测试获取工具列表")
    void testListTools() {
        // 模拟 tools/list 响应
        String mockResponse = """
            {
              "jsonrpc": "2.0",
              "id": "req-123",
              "result": [
                {
                  "name": "read_file",
                  "description": "读取文件内容",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "path": {
                        "type": "string",
                        "description": "文件路径"
                      }
                    },
                    "required": ["path"]
                  }
                },
                {
                  "name": "write_file",
                  "description": "写入文件内容",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "path": {
                        "type": "string",
                        "description": "文件路径"
                      },
                      "content": {
                        "type": "string",
                        "description": "文件内容"
                      }
                    },
                    "required": ["path", "content"]
                  }
                }
              ]
            }
            """;
        
        stubFor(post(urlEqualTo("/mcp"))
                .withHeader("Content-Type", equalTo(MediaType.APPLICATION_JSON_VALUE))
                .withRequestBody(containing("\"method\":\"tools/list\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .withBody(mockResponse)));
        
        // 调用 listTools
        List<McpToolDefinition> tools = mcpClient.listTools();
        
        // 验证结果
        assertNotNull(tools);
        assertEquals(2, tools.size());
        assertEquals("read_file", tools.get(0).getName());
        assertEquals("读取文件内容", tools.get(0).getDescription());
        
        // 验证请求
        verify(postRequestedFor(urlEqualTo("/mcp"))
                .withHeader("Authorization", equalTo("Bearer test-token")));
    }
    
    @Test
    @DisplayName("测试调用工具")
    void testCallTool() {
        // 模拟 tools/call 响应
        String mockResponse = """
            {
              "jsonrpc": "2.0",
              "id": "req-456",
              "result": {
                "success": true,
                "content": "文件内容测试"
              }
            }
            """;
        
        stubFor(post(urlEqualTo("/mcp"))
                .withHeader("Content-Type", equalTo(MediaType.APPLICATION_JSON_VALUE))
                .withRequestBody(containing("\"method\":\"tools/call\""))
                .withRequestBody(containing("\"name\":\"read_file\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .withBody(mockResponse)));
        
        // 调用工具
        Map<String, Object> params = Map.of("path", "/test/file.txt");
        Object result = mcpClient.callTool("read_file", params);
        
        // 验证结果
        assertNotNull(result);
        assertTrue(result instanceof Map);
        
        @SuppressWarnings("unchecked")
        Map<String, Object> resultMap = (Map<String, Object>) result;
        assertTrue((Boolean) resultMap.get("success"));
        assertEquals("文件内容测试", resultMap.get("content"));
    }
    
    @Test
    @DisplayName("测试工具调用错误处理")
    void testCallToolError() {
        // 模拟错误响应
        String mockResponse = """
            {
              "jsonrpc": "2.0",
              "id": "req-789",
              "error": {
                "code": -32000,
                "message": "文件不存在"
              }
            }
            """;
        
        stubFor(post(urlEqualTo("/mcp"))
                .withHeader("Content-Type", equalTo(MediaType.APPLICATION_JSON_VALUE))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .withBody(mockResponse)));
        
        // 调用工具应该抛出异常
        assertThrows(RuntimeException.class, () -> {
            mcpClient.callTool("read_file", Map.of("path", "/nonexistent.txt"));
        });
    }
    
    @Test
    @DisplayName("测试注册到 AgentToolRegistry")
    void testRegisterToAgentToolRegistry() {
        // 模拟 tools/list 响应
        String mockResponse = """
            {
              "jsonrpc": "2.0",
              "id": "req-999",
              "result": [
                {
                  "name": "read_file",
                  "description": "读取文件内容",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "path": {"type": "string"}
                    },
                    "required": ["path"]
                  }
                }
              ]
            }
            """;
        
        stubFor(post(urlEqualTo("/mcp"))
                .withHeader("Content-Type", equalTo(MediaType.APPLICATION_JSON_VALUE))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .withBody(mockResponse)));
        
        // 注册 Client
        clientRegistry.registerClient("test-client", mcpClient);
        
        // 验证工具已注册到 AgentToolRegistry
        AgentTool tool = agentToolRegistry.getTool("test-client_read_file");
        assertNotNull(tool);
        assertEquals("test-client_read_file", tool.getName());
        assertEquals("读取文件内容", tool.getDescription());
        
        // 验证参数 schema
        Map<String, Object> schema = tool.getParameterSchema();
        assertNotNull(schema);
        assertEquals("object", schema.get("type"));
    }
}
