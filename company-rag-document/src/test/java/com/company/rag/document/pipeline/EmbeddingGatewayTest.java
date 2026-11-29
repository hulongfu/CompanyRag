package com.company.rag.document.pipeline;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerAspect;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerConfigurationProperties;
import io.github.resilience4j.spring6.fallback.FallbackDecorators;
import io.github.resilience4j.spring6.fallback.FallbackExecutor;
import io.github.resilience4j.spring6.spelresolver.DefaultSpelResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * EmbeddingGateway 的重试与熔断契约测试。
 *
 * <p>背景：SiliconFlow 对同一请求体会间歇性返回 400/code=20015（服务端抖动伪装成参数错误），
 * 必须在单 chunk 粒度按错误特征重试；同时熔断打开产生的 CallNotPermittedException
 * 既不能被当成瞬时错误重试，也不能被包装，否则步骤级 Retry 会把它当普通失败空转。</p>
 */
@ExtendWith(MockitoExtension.class)
class EmbeddingGatewayTest {

    private static final String TRANSIENT_ERROR =
            "400 - {\"code\":20015,\"message\":\"The parameter is invalid. Please check again.\",\"data\":null}";

    @Mock
    private EmbeddingModel embeddingModel;

    private EmbeddingGateway gateway() {
        return new EmbeddingGateway(embeddingModel);
    }

    /** 网关只收三参，与 DocumentChunk 实体解耦，故无需构造实体。 */
    private float[] invoke(EmbeddingGateway gateway) {
        return gateway.embed("内容", 1L, 1);
    }

    @Test
    void transientServerErrorShouldRetryThenSucceed() {
        // 前两次间歇性 400/20015，第三次成功：必须重试而不是整步失败
        when(embeddingModel.embed(anyString()))
                .thenThrow(new RuntimeException(TRANSIENT_ERROR))
                .thenThrow(new RuntimeException(TRANSIENT_ERROR))
                .thenReturn(new float[]{0.1f, 0.2f});

        float[] result = invoke(gateway());

        assertThat(result).containsExactly(0.1f, 0.2f);
        verify(embeddingModel, times(3)).embed(anyString());
    }

    @Test
    void nonTransientOtherErrorMustFailFast() {
        // 鉴权/维度等非抖动类错误：立即抛出，不做无意义重试
        when(embeddingModel.embed(anyString()))
                .thenThrow(new RuntimeException("401 - Unauthorized"));

        assertThatThrownBy(() -> invoke(gateway()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("401");
        verify(embeddingModel, times(1)).embed(anyString());
    }

    @Test
    void persistentTransientErrorMustGiveUpAfterMaxAttempts() {
        // 4 次全失败：抛出最后一次异常，交给整步失败处理（落 FAILED 等自愈/人工）
        when(embeddingModel.embed(anyString()))
                .thenThrow(new RuntimeException(TRANSIENT_ERROR));

        assertThatThrownBy(() -> invoke(gateway()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("20015");
        verify(embeddingModel, times(4)).embed(anyString());
    }

    @Test
    void callNotPermittedMustNotBeRetried() {
        // 熔断打开后的拒绝不是供应商报错：重试它等于空转，必须原样上抛
        when(embeddingModel.embed(anyString()))
                .thenThrow(CallNotPermittedException
                        .createCallNotPermittedException(CircuitBreaker.ofDefaults("document-embedding")));

        assertThatThrownBy(() -> invoke(gateway()))
                .isInstanceOf(CallNotPermittedException.class);
        verify(embeddingModel, times(1)).embed(anyString());
    }

    @Test
    void callNotPermittedMustNotBeWrapped() {
        // 一旦被包装成其他异常类型，步骤级 Retry 的 ignoreExceptions 就失效，熔断退化成空转
        when(embeddingModel.embed(anyString()))
                .thenThrow(CallNotPermittedException
                        .createCallNotPermittedException(CircuitBreaker.ofDefaults("document-embedding")));

        assertThatThrownBy(() -> invoke(gateway()))
                .isExactlyInstanceOf(CallNotPermittedException.class);
    }

    /**
     * @CircuitBreaker 注解在 Spring AOP 代理下真的生效——这是本设计头号风险（注解静默失效）
     * 的唯一可执行守卫。必须用 AspectJProxyFactory 织入真实的 CircuitBreakerAspect，
     * 直接 new 出来调用等于没测到熔断这一层（配方与 WorkflowHttpClientCircuitBreakerTest 一致）。
     */
    @Test
    void annotationMustTakeEffectThroughSpringAopProxy() {
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(
                CircuitBreakerConfig.custom()
                        .slidingWindowSize(4)
                        .minimumNumberOfCalls(4)
                        .failureRateThreshold(50)
                        .waitDurationInOpenState(Duration.ofSeconds(60))
                        .permittedNumberOfCallsInHalfOpenState(1)
                        .build());

        AspectJProxyFactory factory = new AspectJProxyFactory(new EmbeddingGateway(embeddingModel));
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
        EmbeddingGateway proxied = factory.getProxy();

        when(embeddingModel.embed(anyString())).thenThrow(new RuntimeException(TRANSIENT_ERROR));

        // 4 次业务调用，每次内部重试 4 次全部失败 → 4 个失败样本，达到 minimumNumberOfCalls(4)
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> invoke(proxied)).isInstanceOf(RuntimeException.class);
        }
        verify(embeddingModel, times(16)).embed(anyString());
        assertThat(registry.circuitBreaker("document-embedding").getState())
                .as("注解未织入时熔断器永远不会打开，本断言即为静默失效的探测器")
                .isEqualTo(CircuitBreaker.State.OPEN);

        clearInvocations(embeddingModel);
        assertThatThrownBy(() -> invoke(proxied))
                .isExactlyInstanceOf(CallNotPermittedException.class);
        verify(embeddingModel, never()).embed(anyString());
    }
}
