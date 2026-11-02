package com.company.rag.workflow.dsl.handler;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.dsl.WorkflowHttpClient;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * http 节点是 SSRF 入口（S3）：白名单外请求必须在发起连接之前被拒（S3）。
 * 本测试不真发请求：白名单用例走真实 {@link WorkflowHttpClient}（拒绝路径不触网），
 * 渲染用例用记录入参的桩客户端。
 */
class HttpNodeHandlerTest {

    /** 记录 exchange 入参的桩：不发网络请求，只回固定响应体 */
    private static final class RecordingClient extends WorkflowHttpClient {
        private String method;
        private String url;
        private Map<String, String> headers;
        private String body;
        private int calls;

        RecordingClient() {
            super("api.example.com");
        }

        @Override
        public String exchange(String method, String url, Map<String, String> headers, String body) {
            this.calls++;
            this.method = method;
            this.url = url;
            this.headers = headers;
            this.body = body;
            return "{\"ok\":true}";
        }
    }

    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    private Map<String, Object> state() {
        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(1L, "tenant_1"));
        state.put("input", Map.of("path", "orders", "id", "A-9"));
        return state;
    }

    private Map<String, Object> run(WorkflowHttpClient client, Map<String, Object> config) throws Exception {
        NodeAction action = new HttpNodeHandler(client).compile(new NodeSpec("http_1", "http", "调用", config), ctx);
        return action.apply(new OverAllState(state()));
    }

    @Test
    void rejectsHostOutsideAllowlistWithoutIssuingRequest() throws Exception {
        Map<String, Object> out = run(new WorkflowHttpClient("api.example.com"),
                Map.of("url", "http://evil.internal/x"));
        String text = String.valueOf(out.get("http_1_output"));
        // 命中白名单拒绝分支（而非连接失败分支）即证明请求根本没发出
        assertThat(text).contains("白名单").doesNotContain("请求失败");
    }

    @Test
    void emptyAllowlistRejectsEverything() throws Exception {
        Map<String, Object> out = run(new WorkflowHttpClient(""),
                Map.of("url", "http://api.example.com/orders"));
        // fail-closed：未配置白名单 = 拒绝一切，连合法 host 也不放行
        assertThat(String.valueOf(out.get("http_1_output"))).contains("白名单");
    }

    @Test
    void rejectsNonHttpSchemeBeforeAllowlistCheck() throws Exception {
        // 协议关在 host 关之前：file:// 即便配了白名单也不放行（挡住带 host 的 jar://、gopher:// 同理）
        Map<String, Object> out = run(new WorkflowHttpClient("api.example.com"),
                Map.of("url", "file:///etc/passwd"));
        assertThat(String.valueOf(out.get("http_1_output"))).contains("仅支持 http/https");
    }

    @Test
    void rendersUrlHeadersAndBodyBeforeExchange() throws Exception {
        RecordingClient client = new RecordingClient();
        Map<String, Object> out = run(client, Map.of(
                "method", "POST",
                "url", "https://api.example.com/{{input.path}}",
                "headers", Map.of("X-Id", "{{input.id}}"),
                "body", "{\"id\":\"{{input.id}}\"}"));

        assertThat(client.calls).isEqualTo(1);
        assertThat(client.method).isEqualTo("POST");
        assertThat(client.url).isEqualTo("https://api.example.com/orders");
        assertThat(client.headers).containsEntry("X-Id", "A-9");
        assertThat(client.body).isEqualTo("{\"id\":\"A-9\"}");
        assertThat(out).containsEntry("http_1_output", "{\"ok\":true}");
    }

    @Test
    void defaultsMethodToGet() throws Exception {
        RecordingClient client = new RecordingClient();
        run(client, Map.of("url", "https://api.example.com/orders"));
        assertThat(client.method).isEqualTo("GET");
    }
}
