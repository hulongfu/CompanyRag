package com.company.rag.workflow.dsl;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerAspect;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerConfigurationProperties;
import io.github.resilience4j.spring6.fallback.FallbackDecorators;
import io.github.resilience4j.spring6.fallback.FallbackExecutor;
import io.github.resilience4j.spring6.spelresolver.DefaultSpelResolver;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * http 节点外呼的熔断行为。
 *
 * <p>必须用 {@link AspectJProxyFactory} 把真实的 {@code CircuitBreakerAspect} 织进代理：
 * {@code @CircuitBreaker} 只在 Spring AOP 下生效，直接 new 出来调用等于没测到熔断这一层。
 * 这里刻意不 mock aspect，就是为了复现容器里的织入语义。</p>
 */
class WorkflowHttpClientCircuitBreakerTest {

    /** 端口 1 无监听 → 连接立即被拒，无需真实网络 */
    private static final String DEAD_URL = "http://127.0.0.1:1/orders";

    private final CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(
            CircuitBreakerConfig.custom()
                    .slidingWindowSize(4)
                    .minimumNumberOfCalls(4)
                    .failureRateThreshold(50)
                    .waitDurationInOpenState(Duration.ofSeconds(60))
                    .permittedNumberOfCallsInHalfOpenState(1)
                    .build());

    private WorkflowHttpClient proxiedClient(String allowedHosts) {
        AspectJProxyFactory factory = new AspectJProxyFactory(new WorkflowHttpClient(allowedHosts));
        DefaultSpelResolver spelResolver = new DefaultSpelResolver(
                new SpelExpressionParser(), new DefaultParameterNameDiscoverer(),
                new DefaultListableBeanFactory());
        factory.addAspect(new CircuitBreakerAspect(
                new CircuitBreakerConfigurationProperties(),
                registry,
                List.of(),
                new FallbackExecutor(spelResolver, new FallbackDecorators(List.of())),
                spelResolver));
        factory.setProxyTargetClass(true);
        return factory.getProxy();
    }

    @Test
    void repeatedFailuresReturnDegradedTextAndOpenBreaker() {
        WorkflowHttpClient client = proxiedClient("127.0.0.1");

        for (int i = 0; i < 4; i++) {
            assertThat(client.exchange("GET", DEAD_URL, null, null))
                    .as("请求失败必须降级成文本，不能抛穿打死工作流实例")
                    .startsWith("HTTP 节点请求失败");
        }

        CircuitBreaker breaker = registry.circuitBreaker("workflow-http");
        assertThat(breaker.getMetrics().getNumberOfFailedCalls())
                .as("失败必须抛穿给 aspect 才被计入统计，否则熔断器永远不开")
                .isGreaterThanOrEqualTo(4);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        assertThat(client.exchange("GET", DEAD_URL, null, null))
                .as("OPEN 态下被拒也必须走同一条降级文本，DSL 下游 condition 判据不变")
                .startsWith("HTTP 节点请求失败");
    }

    @Test
    void whitelistRejectionIsNotCountedAsBreakerFailure() {
        WorkflowHttpClient client = proxiedClient("api.example.com");

        for (int i = 0; i < 6; i++) {
            assertThat(client.exchange("GET", DEAD_URL, null, null)).contains("白名单");
        }

        CircuitBreaker breaker = registry.circuitBreaker("workflow-http");
        assertThat(breaker.getMetrics().getNumberOfFailedCalls())
                .as("白名单拒绝属配置拒绝，不该污染上游站点的健康度统计")
                .isZero();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }
}
