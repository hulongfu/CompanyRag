package com.company.rag.workflow.dsl;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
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
    private final RestClient restClient;

    public WorkflowHttpClient(@Value("${app.workflow.http-allowed-hosts:}") String allowedHostsCsv) {
        // 重定向必须关：白名单只校验首跳 URL，若跟随 302，白名单内的站点一句话就能把请求
        // 引进内网（SSRF 经典绕过）。同时设超时，避免外部服务挂死工作流执行线程。
        java.net.http.HttpClient httpClient = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .connectTimeout(java.time.Duration.ofSeconds(5))
                .build();
        org.springframework.http.client.JdkClientHttpRequestFactory requestFactory =
                new org.springframework.http.client.JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(java.time.Duration.ofSeconds(10));
        this.restClient = RestClient.builder().requestFactory(requestFactory).build();
        // 空串 split 后仍有一个空元素，先判 blank，保证「未配置 = 空集合 = 拒绝一切」
        this.allowedHosts = allowedHostsCsv == null || allowedHostsCsv.isBlank()
                ? Set.of()
                : Arrays.stream(allowedHostsCsv.split(","))
                        .map(s -> s.trim().toLowerCase(Locale.ROOT))
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * @return 响应体；host 不在白名单/协议非法时直接返回明确错误文本（属配置拒绝，不进熔断统计），
     *         真实请求异常经熔断降级后返回「HTTP 节点请求失败」文本，DSL 下游 condition 均可判
     */
    @CircuitBreaker(name = "workflow-http", fallbackMethod = "exchangeFallback")
    public String exchange(String method, String url, Map<String, String> headers, String body) {
        String host;
        String scheme;
        try {
            java.net.URI uri = java.net.URI.create(url);
            host = uri.getHost();
            scheme = uri.getScheme();
        } catch (Exception e) {
            return "HTTP 节点 URL 非法: " + url;
        }
        // 只放行 http/https：URI.create("file:///x").getHost() 为 null 已被下一行挡，
        // 但显式判协议可挡住 jar://、gopher:// 等带 host 的非常规协议
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            log.warn("[workflow-http] 拒绝非 http(s) 协议 | scheme={} | url={}", scheme, url);
            return "HTTP 节点仅支持 http/https 协议: " + scheme;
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
            // 必须抛穿而不是吞掉：吞掉后 resilience4j 滑窗里全是成功，熔断器永不打开，
            // 白名单内的站点挂死时会持续占用工作流执行线程。异常统一由 exchangeFallback 转成
            // 与旧实现完全一致的降级文本，DSL 下游 condition 的判据不变。
            log.warn("[workflow-http] 请求失败 | url={} | err={}", url, e.toString());
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * 熔断/异常降级。方法签名必须是「原方法参数 + Throwable」且返回类型一致，resilience4j 才匹配得上。
     * 降级文本会写进 {@code <nodeId>_output}，让工作流实例继续跑得下去而不是被上游抖动打死。
     */
    @SuppressWarnings("unused")
    private String exchangeFallback(String method, String url, Map<String, String> headers,
                                    String body, Throwable t) {
        log.warn("[workflow-http] 熔断/异常降级 | url={} | err={}", url, t.toString());
        return "HTTP 节点请求失败: " + t.getMessage();
    }
}
