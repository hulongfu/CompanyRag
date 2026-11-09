package com.company.rag.mcp.client;

import com.company.rag.mcp.model.JsonRpcRequest;
import com.company.rag.mcp.model.JsonRpcResponse;
import com.company.rag.mcp.model.McpToolDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelOption;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于 Spring WebClient 的 MCP 客户端实现
 * 使用 HTTP + JSON-RPC 2.0 协议与外部 MCP Server 通信
 */
@Slf4j
public class HttpMcpClient implements McpClient {
    
    private final String clientId;
    private final String serverUrl;
    private final int timeout;
    private final Map<String, String> headers;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicReference<String> sessionId = new AtomicReference<>();
    
    public HttpMcpClient(String clientId, String serverUrl, int timeout, Map<String, String> headers) {
        this.clientId = clientId;
        this.serverUrl = serverUrl;
        this.timeout = timeout;
        this.headers = headers != null ? headers : Collections.emptyMap();

        // timeout 此前只被赋值、从未生效，导致不可达端点只能等操作系统 TCP 超时
        // （实测单个请求 42 秒），三个握手请求叠加把应用启动拖长约 2 分钟。
        // 这里把它真正接到 netty：连接超时 + 响应超时；timeout<=0 表示不限制，保持旧行为。
        HttpClient httpClient = HttpClient.create();
        // 仅当端点以域名访问时才启用 IPv6 优先解析：实测本机 IPv4 到部分 Cloudflare 端点
        // （如 search.parallel.ai）被网络黑洞、IPv6 通畅。reactor-netty 会按 resolver 返回的
        // 地址列表顺序尝试连接，故 IPv6 排前、连不通会自动回退 IPv4。IP 直连则保持系统默认解析。
        if (isDomainHost(serverUrl)) {
            httpClient = httpClient.resolver(IPv6PreferredResolverGroup.INSTANCE);
        }
        if (timeout > 0) {
            httpClient = httpClient
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, timeout)
                    .responseTimeout(Duration.ofMillis(timeout));
        }

        this.webClient = WebClient.builder()
                .baseUrl(serverUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(1024 * 1024)) // 1MB
                .build();
        
        this.objectMapper = new ObjectMapper();
    }
    
    @Override
    public String getClientId() {
        return clientId;
    }
    
    @Override
    public void connect() {
        if (connected.get()) {
            return;
        }
        log.info("MCP Client [{}] 正在连接到服务器：{}", clientId, serverUrl);
        // 握手任一步失败都必须抛出并留在未连接态：此前无论成败都先把 connected 置为 true，
        // 导致端点完全不可达时也向上层谎报"连接成功"，注册中心的失败清单与状态快照双双失真。
        boolean initialized = sendInitializeRequest();
        if (!initialized) {
            connected.set(false);
            throw new IllegalStateException("MCP Client [" + clientId + "] initialize 握手失败：" + serverUrl);
        }
        // 发送 notifications/initialized 通知
        sendInitializedNotification();
        connected.set(true);
        log.info("MCP Client [{}] 连接成功", clientId);
    }
    
    @Override
    public void disconnect() {
        if (connected.compareAndSet(true, false)) {
            log.info("MCP Client [{}] 已断开连接", clientId);
        }
    }
    
    @Override
    public boolean isConnected() {
        return connected.get();
    }
    
    @Override
    public List<McpToolDefinition> listTools() {
        try {
            // 构建 tools/list 请求
            JsonRpcRequest request = new JsonRpcRequest();
            request.setJsonrpc("2.0");
            request.setMethod("tools/list");
            request.setId(generateRequestId());
            request.setParams(null);
            
            JsonRpcResponse response = sendRequest(request);
            
            if (response.getError() != null) {
                // 保留远端返回的 JSON-RPC 错误码，供调用方（自愈逻辑）决策
                throw new McpToolException(response.getError().getCode(),
                        "获取工具列表失败：" + response.getError().getMessage());
            }
            
            return convertToToolDefinitions(response.getResult());
        } catch (McpToolException e) {
            // 已带错误码的异常直接上抛，避免被通用包装吞掉错误码
            throw e;
        } catch (Exception e) {
            log.error("MCP Client [{}] 获取工具列表失败", clientId, e);
            throw new RuntimeException("获取工具列表失败：" + e.getMessage(), e);
        }
    }
    
    @Override
    public Object callTool(String toolName, Map<String, Object> params) {
        try {
            // 构建 tools/call 请求
            JsonRpcRequest request = new JsonRpcRequest();
            request.setJsonrpc("2.0");
            request.setMethod("tools/call");
            request.setId(generateRequestId());
            
            // 创建 JsonRpcParams
            JsonRpcRequest.JsonRpcParams jsonRpcParams = new JsonRpcRequest.JsonRpcParams();
            jsonRpcParams.setName(toolName);
            jsonRpcParams.setArguments(params != null ? params : Map.of());
            request.setParams(jsonRpcParams);
            
            JsonRpcResponse response = sendRequest(request);
            
            if (response.getError() != null) {
                // 保留远端返回的 JSON-RPC 错误码，供调用方（自愈逻辑）决策
                throw new McpToolException(response.getError().getCode(),
                        "调用工具 " + toolName + " 失败：" + response.getError().getMessage());
            }
            
            return response.getResult();
        } catch (McpToolException e) {
            // 已带错误码的异常直接上抛，避免被通用包装吞掉错误码
            throw e;
        } catch (Exception e) {
            log.error("MCP Client [{}] 调用工具 {} 失败", clientId, toolName, e);
            throw new RuntimeException("调用工具 " + toolName + " 失败：" + e.getMessage(), e);
        }
    }
    
    @Override
    public boolean ping() {
        try {
            // 复用现有连接探活：能成功拉取工具列表即视为可达
            listTools();
            return true;
        } catch (Exception e) {
            log.warn("MCP Client [{}] 探活失败：{}", clientId, e.getMessage());
            return false;
        }
    }

    @Override
    public List<McpToolDefinition> listToolsRemote() {
        // HttpMcpClient 无本地工具缓存，listTools() 每次均直连远端，故直接复用
        return listTools();
    }
    
    /**
     * 生成请求 ID
     */
    private String generateRequestId() {
        return "req-" + System.currentTimeMillis() + "-" + clientId;
    }
    
    /**
     * 发送 initialize 请求
     *
     * @return true 表示拿到了对端的 JSON-RPC 响应（端点可达）；false 表示网络/HTTP 层失败
     */
    private boolean sendInitializeRequest() {
        try {
            JsonRpcRequest request = new JsonRpcRequest();
            request.setJsonrpc("2.0");
            request.setMethod("initialize");
            request.setId(generateRequestId());
            request.setParams(Map.of(
                "protocolVersion", "2024-11-05",
                "capabilities", Map.of(),
                "clientInfo", Map.of("name", clientId, "version", "1.0.0")
            ));
            
            JsonRpcResponse response = sendRequest(request, false); // initialize 请求不需要 session ID
            if (response.getError() != null) {
                log.warn("MCP Client [{}] initialize 失败：{}", clientId, response.getError().getMessage());
            } else {
                // 从响应中提取 session ID（如果服务器返回了）
                // MCP HTTP SSE 传输中，session ID 通常在 HTTP 响应头中，但有些服务器会放在 result 中
                log.debug("MCP Client [{}] initialize 响应：{}", clientId, response.getResult());
            }
            // 能拿到响应即视为端点可达；JSON-RPC 层面的 error 属协议协商细节，不改判连接结果
            return true;
        } catch (Exception e) {
            log.warn("MCP Client [{}] initialize 请求失败", clientId, e);
            return false;
        }
    }
    
    /**
     * 发送 notifications/initialized 通知（不带 id）
     */
    private void sendInitializedNotification() {
        try {
            JsonRpcRequest request = new JsonRpcRequest();
            request.setJsonrpc("2.0");
            request.setMethod("notifications/initialized");
            request.setId(null); // 通知不带 id
            request.setParams(null);
            
            // 发送通知（不等待响应）
            String requestBody = objectMapper.writeValueAsString(request);
            log.debug("MCP Client [{}] 发送 initialized 通知：{}", clientId, requestBody);
            
            // 通知也需要接受 SSE 格式（MCP 协议要求）
            webClient.post()
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                    .headers(httpHeaders -> {
                        headers.forEach(httpHeaders::add);
                        // 添加 session ID（initialize 后必须携带）
                        if (sessionId.get() != null) {
                            httpHeaders.add("Mcp-Session-Id", sessionId.get());
                        }
                    })
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();
            
            log.debug("MCP Client [{}] initialized 通知发送成功", clientId);
        } catch (Exception e) {
            log.warn("MCP Client [{}] initialized 通知失败：{}", clientId, e.getMessage());
        }
    }
    
    /**
     * 发送 JSON-RPC 请求
     */
    private JsonRpcResponse sendRequest(JsonRpcRequest request) {
        return sendRequest(request, true);
    }
    
    /**
     * 发送 JSON-RPC 请求
     * @param request JSON-RPC 请求
     * @param requireSession 是否需要 session ID
     */
    private JsonRpcResponse sendRequest(JsonRpcRequest request, boolean requireSession) {
        try {
            String requestBody = objectMapper.writeValueAsString(request);
            log.debug("MCP Client [{}] 发送请求：{}", clientId, requestBody);
            
            // 使用 exchangeToMono 获取响应头和响应体
            String responseBody = webClient.post()
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                    .headers(httpHeaders -> {
                        // 添加自定义 headers
                        headers.forEach(httpHeaders::add);
                        // 添加 session ID（如果需要）
                        if (requireSession && sessionId.get() != null) {
                            httpHeaders.add("Mcp-Session-Id", sessionId.get());
                        }
                    })
                    .bodyValue(requestBody)
                    .exchangeToMono(clientResponse -> {
                        // 从响应头中提取 session ID（如果是 initialize 响应）
                        String newSessionId = clientResponse.headers().header("Mcp-Session-Id").stream().findFirst().orElse(null);
                        if (newSessionId != null && !requireSession) {
                            sessionId.set(newSessionId);
                            log.info("MCP Client [{}] 从响应头获取到 session ID: {}", clientId, sessionId.get());
                        }
                        // 检查响应状态
                        if (!clientResponse.statusCode().is2xxSuccessful()) {
                            return clientResponse.createException().flatMap(Mono::error);
                        }
                        return clientResponse.bodyToMono(String.class);
                    })
                    .block();
            
            log.debug("MCP Client [{}] 接收响应：{}", clientId, responseBody);
            
            // 解析 SSE 格式响应
            String jsonContent = parseSseResponse(responseBody);
            
            return objectMapper.readValue(jsonContent, JsonRpcResponse.class);
        } catch (WebClientResponseException e) {
            log.error("MCP Client [{}] HTTP 请求失败：{} - {}", clientId, e.getStatusCode(), e.getResponseBodyAsString());
            throw new RuntimeException("HTTP 请求失败：" + e.getMessage(), e);
        } catch (JsonProcessingException e) {
            log.error("MCP Client [{}] JSON 处理失败", clientId, e);
            throw new RuntimeException("JSON 处理失败：" + e.getMessage(), e);
        }
    }
    
    /**
     * 解析 SSE (Server-Sent Events) 格式响应
     * SSE 格式示例:
     * event: message
     * data: {"jsonrpc":"2.0","id":"123","result":{}}
     * 
     * @param sseResponse SSE 响应文本
     * @return 提取的 JSON 内容
     */
    private String parseSseResponse(String sseResponse) {
        if (sseResponse == null || sseResponse.isEmpty()) {
            throw new RuntimeException("SSE 响应为空");
        }
        
        // 如果是纯 JSON，直接返回
        String trimmed = sseResponse.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed;
        }
        
        // 解析 SSE 格式：提取 data: 后面的内容
        String[] lines = sseResponse.split("\\r?\\n");
        StringBuilder jsonData = new StringBuilder();
        
        for (String line : lines) {
            if (line.startsWith("data:")) {
                // 提取 data: 后面的 JSON 内容
                String jsonLine = line.substring(5).trim();
                if (!jsonLine.isEmpty()) {
                    if (jsonData.length() > 0) {
                        jsonData.append("\n");
                    }
                    jsonData.append(jsonLine);
                }
            }
        }
        
        String result = jsonData.toString();
        if (result.isEmpty()) {
            throw new RuntimeException("SSE 响应中未找到 data 行，原始响应：" + sseResponse);
        }
        
        log.debug("MCP Client [{}] 从 SSE 中提取 JSON: {}", clientId, result);
        return result;
    }
    
    /**
     * 将结果转换为工具定义列表
     */
    @SuppressWarnings("unchecked")
    private List<McpToolDefinition> convertToToolDefinitions(Object result) {
        if (result == null) {
            return Collections.emptyList();
        }
        
        try {
            // MCP 服务器返回格式：{"tools": [...]}
            // 先提取 tools 字段
            if (result instanceof Map) {
                Map<?, ?> resultMap = (Map<?, ?>) result;
                Object toolsObj = resultMap.get("tools");
                if (toolsObj instanceof List) {
                    List<?> toolsList = (List<?>) toolsObj;
                    List<McpToolDefinition> toolDefinitions = new java.util.ArrayList<>();
                    for (Object tool : toolsList) {
                        if (tool instanceof Map) {
                            // 将 Map 转换为 JSON 字符串，再反序列化为 McpToolDefinition
                            String toolJson = objectMapper.writeValueAsString(tool);
                            McpToolDefinition definition = objectMapper.readValue(toolJson, McpToolDefinition.class);
                            toolDefinitions.add(definition);
                        }
                    }
                    return toolDefinitions;
                }
            }
            
            // 如果结果已经是 McpToolDefinition 列表，直接返回（向后兼容）
            if (result instanceof List) {
                List<?> list = (List<?>) result;
                if (!list.isEmpty() && list.get(0) instanceof McpToolDefinition) {
                    return (List<McpToolDefinition>) list;
                }
            }
            
            // 否则从 JSON 转换
            String json = objectMapper.writeValueAsString(result);
            return objectMapper.readValue(json, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, McpToolDefinition.class));
        } catch (Exception e) {
            log.error("转换工具定义列表失败", e);
            throw new RuntimeException("转换工具定义列表失败：" + e.getMessage(), e);
        }
    }

    /**
     * 判断 serverUrl 的主机部分是否为域名（而非 IP 字面量）。
     * <p>
     * 仅当是域名时才值得做 IPv6 优先解析——IP 直连时地址家族由字面量本身决定，
     * 用 IPv6 优先 resolver 没有意义，反而可能引入解析开销，故保持默认。
     */
    static boolean isDomainHost(String serverUrl) {
        if (serverUrl == null || serverUrl.isEmpty()) {
            return false;
        }
        try {
            String host = URI.create(serverUrl).getHost();
            if (host == null || host.isEmpty()) {
                return false;
            }
            // 能解析为 IP 字面量说明是 IP 直连（含 IPv6 [] 形式由 URI 已剥掉括号）
            return !isIpLiteral(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 宽松判断字符串是否为 IPv4/IPv6 字面量（不触发 DNS）。
     */
    static boolean isIpLiteral(String host) {
        // IPv6 地址包含冒号；IPv4 用点分十进制，且不可能是字母域名
        if (host.indexOf(':') >= 0) {
            return true;
        }
        // 尝试用 InetAddress 的解析能力判定 IPv4：仅当全数字+点才可能是 IPv4
        String[] parts = host.split("\\.");
        if (parts.length == 4) {
            for (String p : parts) {
                if (p.isEmpty() || p.length() > 3) {
                    return false;
                }
                for (int i = 0; i < p.length(); i++) {
                    if (!Character.isDigit(p.charAt(i))) {
                        return false;
                    }
                }
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * 在所有解析出的地址中优先选择 IPv6 地址的 resolver。
     * <p>
     * 背景：本机 IPv4 到部分 Cloudflare 端点（如 search.parallel.ai）被网络黑洞，IPv6 通畅。
     * 默认的 DefaultAddressResolverGroup 通常返回系统顺序（本机为 IPv4 优先），会命中断路的 IPv4。
     * 本实现把所有 IPv6 地址排到 IPv4 之前，仅影响启用了该 resolver 的 MCP 客户端。
     */
    private static final class IPv6PreferredResolverGroup extends AddressResolverGroup<InetSocketAddress> {
        /** 单例，避免为每个 HttpClient 重复创建 */
        static final IPv6PreferredResolverGroup INSTANCE = new IPv6PreferredResolverGroup();

        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            // 复用默认 resolver 的解析能力（走本机 DNS），只替换"地址排序"这一环
            AddressResolver<InetSocketAddress> delegate = DefaultAddressResolverGroup.INSTANCE.getResolver(executor);
            return new ForwardingAddressResolver(executor, delegate);
        }
    }

    /**
     * 转发到默认 resolver，但把待连接地址重排为 IPv6 优先。
     */
    private static final class ForwardingAddressResolver implements AddressResolver<InetSocketAddress> {
        private final EventExecutor executor;
        private final AddressResolver<InetSocketAddress> delegate;

        ForwardingAddressResolver(EventExecutor executor, AddressResolver<InetSocketAddress> delegate) {
            this.executor = executor;
            this.delegate = delegate;
        }

        @Override
        public boolean isSupported(SocketAddress address) {
            return delegate.isSupported(address);
        }

        @Override
        public boolean isResolved(SocketAddress address) {
            return delegate.isResolved(address);
        }

        @Override
        public Future<InetSocketAddress> resolve(SocketAddress address) {
            return delegate.resolve(address);
        }

        @Override
        public Future<InetSocketAddress> resolve(SocketAddress address, Promise<InetSocketAddress> promise) {
            return delegate.resolve(address, promise);
        }

        @Override
        public Future<List<InetSocketAddress>> resolveAll(SocketAddress address) {
            Promise<List<InetSocketAddress>> promise = executor.newPromise();
            resolveAll(address, promise);
            return promise;
        }

        @Override
        public Future<List<InetSocketAddress>> resolveAll(SocketAddress address, Promise<List<InetSocketAddress>> promise) {
            // delegate 与 promise 都在同一 EventExecutor 上操作，listener 一定在该 executor 执行，
            // 回填 promise 无需额外线程切换，天然线程安全。
            delegate.resolveAll(address).addListener(f -> {
                if (f.isSuccess()) {
                    // netty listener 泛型丢失（f 为 Future<? super V>），需显式转换
                    @SuppressWarnings("unchecked")
                    List<InetSocketAddress> resolved = (List<InetSocketAddress>) f.getNow();
                    promise.setSuccess(sortIpv6First(resolved));
                } else {
                    promise.setFailure(f.cause());
                }
            });
            return promise;
        }

        @Override
        public void close() {
            delegate.close();
        }

        /**
         * 稳定排序：IPv6 地址排前面，IPv4 排后面（保持同族内部原有相对顺序）。
         */
        private List<InetSocketAddress> sortIpv6First(List<InetSocketAddress> addresses) {
            if (addresses == null || addresses.isEmpty()) {
                return addresses;
            }
            List<InetSocketAddress> sorted = new ArrayList<>(addresses);
            sorted.sort(Comparator.comparing((InetSocketAddress a) -> a.getAddress() instanceof Inet6Address ? 0 : 1));
            return Collections.unmodifiableList(sorted);
        }
    }
}
