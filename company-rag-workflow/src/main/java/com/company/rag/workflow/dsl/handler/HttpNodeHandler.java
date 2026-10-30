package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.dsl.WorkflowHttpClient;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * http 节点：url/body/headers 全部先经变量渲染，再交 {@link WorkflowHttpClient}
 * （白名单校验在客户端内，SSRF 防线见该类注释）。
 */
@Component
public class HttpNodeHandler implements NodeSpecHandler {

    private static final String CONFIG_METHOD = "method";
    private static final String CONFIG_URL = "url";
    private static final String CONFIG_HEADERS = "headers";
    private static final String CONFIG_BODY = "body";
    private static final String DEFAULT_METHOD = "GET";

    private final WorkflowHttpClient httpClient;

    public HttpNodeHandler(WorkflowHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public String type() {
        return "http";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        Map<String, Object> config = spec.config() == null ? Map.of() : spec.config();
        String methodTemplate = String.valueOf(config.getOrDefault(CONFIG_METHOD, DEFAULT_METHOD));
        String urlTemplate = String.valueOf(config.getOrDefault(CONFIG_URL, ""));
        Object headersRaw = config.get(CONFIG_HEADERS);
        Object bodyRaw = config.get(CONFIG_BODY);
        String bodyTemplate = bodyRaw == null ? null : String.valueOf(bodyRaw);
        return ctx.wrap(spec, state -> {
            Map<String, String> headers = new HashMap<>();
            if (headersRaw instanceof Map<?, ?> map) {
                map.forEach((k, v) -> headers.put(String.valueOf(k),
                        ctx.resolver().resolveText(state, v == null ? "" : String.valueOf(v))));
            }
            String result = httpClient.exchange(
                    ctx.resolver().resolveText(state, methodTemplate),
                    ctx.resolver().resolveText(state, urlTemplate),
                    headers,
                    bodyTemplate == null ? null : ctx.resolver().resolveText(state, bodyTemplate));
            return Map.of(spec.id() + WorkflowKeys.OUTPUT_SUFFIX, result);
        });
    }
}
