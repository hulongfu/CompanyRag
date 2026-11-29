package com.company.rag.document.pipeline;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;

/**
 * 文档向量化网关：把一段文本转成向量，并<b>独占</b>「重试 + 熔断」两件事。
 *
 * <p>不变式一：熔断器统计单元是<b>一次 chunk 的业务成败</b>，故 {@code @CircuitBreaker}
 * 必须落在本类 public 的 {@link #embed(String, Long, Integer)} 上、而非
 * {@link #embedWithRetry(String, Long, Integer)} 的内部循环。否则单个 chunk 的 4 次抖动
 * 会占满滑动窗口，统计口径从「业务失败」漂移成「HTTP 调用失败」，熔断器退化成抖动放大器。</p>
 *
 * <p>不变式二：{@code CallNotPermittedException} 必须原样上抛、不得包装。
 * 一旦在本类内 catch 后包成其他异常类型，步骤级 Retry 的
 * {@code ignoreExceptions(CallNotPermittedException)} 就失效，熔断打开后仍会空转重试。</p>
 *
 * <p>签名收 {@code chunkId / chunkIndex} 而非 {@code DocumentChunk}：重试日志需要这两个字段，
 * 同时让网关与 MyBatis 实体解耦。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmbeddingGateway {

    /** 单 chunk 的 Embedding 重试次数（覆盖服务端间歇性 400/20015 抖动） */
    private static final int EMBED_MAX_ATTEMPTS = 4;

    /** 重试线性退避基数（毫秒） */
    private static final long EMBED_RETRY_BACKOFF_MS = 500L;

    private final EmbeddingModel embeddingModel;

    /**
     * 向量化入口。熔断器只配 name、<b>不配降级回退方法</b>：向量化没有降级语义，
     * 返回零向量会被写进 vector_store 产生「看起来成功、实际永远检索不到」的脏数据，
     * 并把文档误标为已完成——比直接失败更糟。失败由步骤落 FAILED、文档级自愈冷却后重投。
     */
    @CircuitBreaker(name = "document-embedding")
    public float[] embed(String content, Long chunkId, Integer chunkIndex) {
        return embedWithRetry(content, chunkId, chunkIndex);
    }

    /**
     * 单 chunk 向量化重试。
     *
     * <p>为什么必须在这里重试：实测 SiliconFlow 对同一请求体会<b>间歇性</b>返回
     * {@code 400 / code=20015 "The parameter is invalid"}（40 次同体请求约 2 次失败，与内容长度无关，
     * 同一内容重试即成功），属服务端抖动而非参数错误。Spring AI 把它包成
     * {@code NonTransientAiException}（不可重试），故 {@code RetryUtils} 与整步重试都不会再试。</p>
     *
     * <p>整步重试在这里不可行：一篇文档数百个 chunk，单次成功率约 96% 时整步全过概率约 0.96^N
     * 趋近于 0，必然反复失败并把发布态卡在 PUBLISHING。故重试下沉到 chunk 粒度。</p>
     *
     * <p>失败判定只针对该特征错误，其他异常（鉴权、维度、真实参数错误）立即抛出，不做无意义重试。</p>
     */
    private float[] embedWithRetry(String content, Long chunkId, Integer chunkIndex) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= EMBED_MAX_ATTEMPTS; attempt++) {
            try {
                return embeddingModel.embed(content);
            } catch (RuntimeException e) {
                if (!isTransientEmbeddingError(e)) {
                    throw e;
                }
                last = e;
                log.warn("Embedding 瞬时失败，准备重试 | chunkId={} | chunkIndex={} | attempt={}/{} | error={}",
                        chunkId, chunkIndex, attempt, EMBED_MAX_ATTEMPTS, e.getMessage());
                sleepBeforeRetry(attempt);
            }
        }
        throw last;
    }

    /**
     * 判定是否为可重试的 Embedding 瞬时错误：服务端把抖动伪装成 400 参数错误返回，
     * 只能按错误特征识别（code=20015 / "parameter is invalid"），不能依赖异常类型。
     */
    private boolean isTransientEmbeddingError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && (msg.contains("20015") || msg.contains("parameter is invalid"))) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** 线性退避，给服务端一点恢复时间；被打断则停止重试节奏并让出标志位。 */
    private void sleepBeforeRetry(int attempt) {
        if (attempt >= EMBED_MAX_ATTEMPTS) {
            return;
        }
        try {
            Thread.sleep(EMBED_RETRY_BACKOFF_MS * attempt);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
