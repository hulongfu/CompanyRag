package com.company.rag.workflow.dsl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * http 节点专用的最小 HTTP 客户端。
 *
 * <p><b>安全红线（SSRF，S3）</b>：目标 host 必须在白名单内才发起连接；
 * 白名单为空 = 拒绝一切（fail-closed）。DSL 由租户提供，等同用户输入，
 * 不加白名单等于把内网探测能力开放给租户。</p>
 *
 * <p>自建 {@code RestClient.create()} 而非注入容器实例：容器里的 RestClient
 * 可能带全局拦截器/超时语义，与「工作流单次外呼」语义混淆。</p>
 */
@Slf4j
@Component
public class WorkflowHttpClient {

    private final Set<String> allowedHosts;
    private final RestClient restClient = RestClient.create();

    public WorkflowHttpClient(@Value("${app.workflow.http-allowed-hosts:}") String allowedHostsCsv) {
        // 空串 split 后仍有一个空元素，先判 blank，保证「未配置 = 空集合 = 拒绝一切」
        this.allowedHosts = allowedHostsCsv == null || allowedHostsCsv.isBlank()
                ? Set.of()
                : Arrays.stream(allowedHostsCsv.split(","))
                        .map(s -> s.trim().toLowerCase(Locale.ROOT))
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toUnmodifiableSet());
    }

    /** @return 响应体；host 不在白名单时返回明确错误文本（不抛穿，让 DSL 下游 condition 可判） */
    public String exchange(String method, String url, Map<String, String> headers, String body) {
        String host;
        try {
            host = java.net.URI.create(url).getHost();
        } catch (Exception e) {
            return "HTTP 节点 URL 非法: " + url;
        }
        if (host == null || !allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            log.warn("[workflow-http] 拒绝白名单外请求 | host={} | url={}", host, url);
            return "HTTP 节点目标不在白名单内: " + host;
        }
        try {
            RestClient.RequestBodySpec spec = restClient.method(HttpMethod.valueOf(method.toUpperCase(Locale.ROOT)))
                    .uri(url);
            if (headers != null) {
                headers.forEach(spec::header);
            }
            if (body != null && !body.isBlank()) {
                spec.body(body);
            }
            return spec.retrieve().body(String.class);
        } catch (Exception e) {
            log.warn("[workflow-http] 请求失败 | url={} | err={}", url, e.toString());
            return "HTTP 节点请求失败: " + e.getMessage();
        }
    }
}
