package com.company.rag.document.pipeline;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤级重试对「熔断拒绝」与「普通异常」的差异化处理。
 *
 * <p>熔断打开期间 CallNotPermittedException 必然立即重现（半开要等 30s，而重试窗口只有 2s），
 * 重试它在数学上保证全部失败，只会让文档晚 2 秒落 FAILED 并打出误导性日志，
 * 故必须用 ignoreExceptions 直接放弃，交给文档级自愈在分钟级冷却后重投。</p>
 */
class DocumentPipelineRecoverTest {

    private DocumentPipelineRecover recover;

    @BeforeEach
    void setUp() {
        recover = new DocumentPipelineRecover();
        // 裸 new 时 @Value 字段为 0，maxAttempts=0 会让 RetryConfig 构建直接抛 IllegalArgument，必须先注入
        ReflectionTestUtils.setField(recover, "retryIntervalMs", 1L);
        ReflectionTestUtils.setField(recover, "defaultMaxAttempts", 3);
        ReflectionTestUtils.setField(recover, "vectorizeMaxAttempts", 3);
    }

    @Test
    void callNotPermittedMustNotBeRetried() {
        AtomicInteger invocations = new AtomicInteger();

        assertThatThrownBy(() -> recover.executeWithRetry("VECTORIZE", true, () -> {
            invocations.incrementAndGet();
            throw CallNotPermittedException
                    .createCallNotPermittedException(CircuitBreaker.ofDefaults("document-embedding"));
        })).isExactlyInstanceOf(CallNotPermittedException.class);

        assertThat(invocations.get())
                .as("熔断打开即放弃，重试它只会晚 2 秒落 FAILED 并制造误导性日志")
                .isEqualTo(1);
    }

    @Test
    void ordinaryExceptionShouldStillBeRetried() {
        AtomicInteger invocations = new AtomicInteger();

        assertThatThrownBy(() -> recover.executeWithRetry("CHUNK", false, () -> {
            invocations.incrementAndGet();
            throw new RuntimeException("boom");
        })).isInstanceOf(RuntimeException.class).hasMessageContaining("boom");

        assertThat(invocations.get())
                .as("成对用例：只测「熔断不重试」无法证明普通异常的重试能力未被顺手关掉")
                .isEqualTo(3);
    }
}
