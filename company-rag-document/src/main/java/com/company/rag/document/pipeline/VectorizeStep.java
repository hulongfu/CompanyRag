package com.company.rag.document.pipeline;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.rag.document.entity.Document;
import com.company.rag.document.entity.DocumentChunk;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.tenant.context.TenantSqlHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 向量化步骤（可重试、幂等）：
 * 按 documentId 读取已落库 chunk → 生成向量 → 手写 JDBC 写入 vector_store，
 * 靠 {@code vector_store.chunk_id} 部分唯一索引 + {@code ON CONFLICT} 去重，
 * 崩溃恢复重跑时不会产生重复向量。
 *
 * <p>说明：Spring AI 的 PgVectorStore 不维护 V4 新增的 chunk_id 列，无法实现幂等，
 * 故本步骤绕过 PgVectorStore，直接用 JDBC + EmbeddingModel 手工入库。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorizeStep implements DocumentPipelineStep {

    /** 单 chunk 的 Embedding 重试次数（覆盖服务端间歇性 400/20015 抖动） */
    private static final int EMBED_MAX_ATTEMPTS = 4;

    /** 重试线性退避基数（毫秒） */
    private static final long EMBED_RETRY_BACKOFF_MS = 500L;

    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper chunkMapper;
    private final EmbeddingModel embeddingModel;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public String name() {
        return "VECTORIZE";
    }

    @Override
    public void execute(PipelineTask task) {
        Document doc = documentMapper.selectById(task.getDocumentId());
        if (doc == null) {
            throw new PipelineNotFoundAfterDelete("文档已被删除，终止向量化 | taskId=" + task.getTaskId());
        }
        List<DocumentChunk> chunks = chunkMapper.selectList(
                new LambdaQueryWrapper<DocumentChunk>().eq(DocumentChunk::getDocumentId, doc.getId()));

        String vectorTable = TenantSqlHelper.getQualifiedTableName(TenantSqlHelper.requireSchema(), "vector_store");
        int inserted = 0;
        int skipped = 0;
        for (DocumentChunk chunk : chunks) {
            float[] embedding = embedWithRetry(chunk);
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("documentId", doc.getId());
            metadata.put("tenantId", task.getTenantId());
            metadata.put("documentName", doc.getFileName() != null ? doc.getFileName() : "未知");
            metadata.put("chunkIndex", chunk.getChunkIndex());
            metadata.put("chunkId", chunk.getId());

            int rows = jdbcTemplate.update(
                    "INSERT INTO " + vectorTable + " (id, content, metadata, embedding, chunk_id) "
                            + "VALUES (?, ?, ?::jsonb, ?::vector, ?) "
                            + "ON CONFLICT (chunk_id) WHERE chunk_id IS NOT NULL DO NOTHING",
                    UUID.randomUUID(),
                    chunk.getContent(),
                    toJson(metadata),
                    toVectorString(embedding),
                    chunk.getId());
            if (rows > 0) {
                inserted++;
            } else {
                skipped++;
            }
        }

        doc.setStatus(2); // 已完成
        documentMapper.updateById(doc);
        log.info("向量化完成 | documentId={} | inserted={} | skipped={}", doc.getId(), inserted, skipped);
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
    private float[] embedWithRetry(DocumentChunk chunk) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= EMBED_MAX_ATTEMPTS; attempt++) {
            try {
                return embeddingModel.embed(chunk.getContent());
            } catch (RuntimeException e) {
                if (!isTransientEmbeddingError(e)) {
                    throw e;
                }
                last = e;
                log.warn("Embedding 瞬时失败，准备重试 | chunkId={} | chunkIndex={} | attempt={}/{} | error={}",
                        chunk.getId(), chunk.getChunkIndex(), attempt, EMBED_MAX_ATTEMPTS, e.getMessage());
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

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("序列化 metadata 失败", e);
        }
    }

    private String toVectorString(float[] embedding) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(embedding[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}