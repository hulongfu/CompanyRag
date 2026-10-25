package com.company.rag.document.pipeline;

import com.company.rag.document.entity.DocumentChunk;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * VectorizeStep 的 chunk 粒度 Embedding 重试测试。
 *
 * <p>背景：SiliconFlow 对同一请求体会间歇性返回 400/code=20015（服务端抖动伪装成参数错误，
 * 实测与内容长度无关），Spring AI 包成 NonTransientAiException 后整步重试不会生效，
 * 必须在单 chunk 粒度按错误特征重试。</p>
 */
@ExtendWith(MockitoExtension.class)
class VectorizeStepEmbedRetryTest {

    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentChunkMapper chunkMapper;
    @Mock
    private EmbeddingModel embeddingModel;
    @Mock
    private JdbcTemplate jdbcTemplate;

    private VectorizeStep step;

    @BeforeEach
    void setUp() {
        step = new VectorizeStep(documentMapper, chunkMapper, embeddingModel, jdbcTemplate);
    }

    private DocumentChunk chunk(long id, String content) {
        DocumentChunk c = new DocumentChunk();
        c.setId(id);
        c.setChunkIndex((int) id);
        c.setContent(content);
        return c;
    }

    private float[] invokeEmbed(DocumentChunk c) {
        return ReflectionTestUtils.invokeMethod(step, "embedWithRetry", c);
    }

    @Test
    void transientServerErrorShouldRetryThenSucceed() {
        // 前两次间歇性 400/20015，第三次成功：必须重试而不是整步失败
        when(embeddingModel.embed(anyString()))
                .thenThrow(new RuntimeException("400 - {\"code\":20015,\"message\":\"The parameter is invalid. Please check again.\",\"data\":null}"))
                .thenThrow(new RuntimeException("400 - {\"code\":20015,\"message\":\"The parameter is invalid. Please check again.\",\"data\":null}"))
                .thenReturn(new float[]{0.1f, 0.2f});

        float[] result = invokeEmbed(chunk(1L, "内容"));

        assertThat(result).containsExactly(0.1f, 0.2f);
        verify(embeddingModel, times(3)).embed(anyString());
    }

    @Test
    void nonTransientOtherErrorMustFailFast() {
        // 鉴权/维度等非抖动类错误：立即抛出，不做无意义重试
        when(embeddingModel.embed(anyString()))
                .thenThrow(new RuntimeException("401 - Unauthorized"));

        assertThatThrownBy(() -> invokeEmbed(chunk(2L, "内容")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("401");
        verify(embeddingModel, times(1)).embed(anyString());
    }

    @Test
    void persistentTransientErrorMustGiveUpAfterMaxAttempts() {
        // 4 次全失败：抛出最后一次异常，交给整步失败处理（落 FAILED 等自愈/人工）
        when(embeddingModel.embed(anyString()))
                .thenThrow(new RuntimeException("400 - {\"code\":20015,\"message\":\"The parameter is invalid. Please check again.\",\"data\":null}"));

        assertThatThrownBy(() -> invokeEmbed(chunk(3L, "内容")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("20015");
        verify(embeddingModel, times(4)).embed(anyString());
    }
}
