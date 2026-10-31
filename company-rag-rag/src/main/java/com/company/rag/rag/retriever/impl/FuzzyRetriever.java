package com.company.rag.rag.retriever.impl;

import com.company.rag.rag.config.KeywordSearchProperties;
import com.company.rag.rag.model.RagResult;
import com.company.rag.tenant.context.TenantSqlHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 模糊匹配器（PostgreSQL pg_trgm）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FuzzyRetriever {
    
    private final JdbcTemplate jdbcTemplate;

    private final KeywordSearchProperties keywordProperties;

    /**
     * 模糊匹配
     * @param query 查询文本
     * @param topK 返回数量
     * @return 检索结果
     */
    public List<RagResult.ChunkResult> retrieve(String query, int topK) {
        // 获取租户 schema 并拼接表名，确保租户隔离
        String schema = TenantSqlHelper.requireSchema();
        String table = TenantSqlHelper.getQualifiedTableName(schema, "vector_store");

        if (!keywordProperties.isEnabled()) {
            BoundSql legacy = buildLegacySearchSql(table, query, topK);
            return convertToChunkResults(
                    jdbcTemplate.queryForList(legacy.sql(), legacy.params().toArray()));
        }

        BoundSql bound = buildSearchSql(table, query, topK);
        if (bound == null) {
            // 纯符号 / 单字 query：无可用关键词，整串相似度对中文恒 0，不打无效 SQL
            return List.of();
        }
        return convertToChunkResults(jdbcTemplate.queryForList(bound.sql(), bound.params().toArray()));
    }

    /**
     * 按关键词做模糊匹配：取各 term 与 content 的 word_similarity 最大值作为得分。
     *
     * <p>必须喂 term 而非整句：真机实测整句 word_similarity 最大值仅 0.333（阈值 0.3 下近乎全灭），
     * term 化后最大值可达 1.0 且有区分度。该谓词不走索引，依赖关键词数量上限控制成本。</p>
     *
     * @return 组装好的 SQL 与参数；无可用关键词时返回 {@code null}，由调用方降级为空结果
     */
    BoundSql buildSearchSql(String table, String query, int topK) {
        List<String> terms = KeywordExtractor.extract(query, keywordProperties.getMaxTerms());
        if (terms.isEmpty()) {
            return null;
        }

        String greatest = terms.stream()
                .map(t -> "word_similarity(?, content)")
                .collect(Collectors.joining(", "));

        String sql = "SELECT id, content, metadata, GREATEST(" + greatest + ") AS score "
                + "FROM " + table + " "
                + "WHERE GREATEST(" + greatest + ") > ? "
                + "ORDER BY score DESC "
                + "LIMIT ?";

        // 参数顺序：SELECT 的 term 组 → WHERE 的 term 组 → 阈值 → topK
        List<Object> params = new ArrayList<>();
        params.addAll(terms);
        params.addAll(terms);
        params.add(keywordProperties.getFuzzyThreshold());
        params.add(topK);
        return new BoundSql(sql, params, terms);
    }

    /** 修复前的整串相似度路径，仅在 rag.keyword.enabled=false 时作为回退开关使用。 */
    BoundSql buildLegacySearchSql(String table, String query, int topK) {
        String sql = "SELECT id, content, metadata, " +
                "similarity(content, ?) AS score " +
                "FROM " + table + " " +
                "WHERE similarity(content, ?) > 0.1 " +
                "ORDER BY score DESC " +
                "LIMIT ?";
        return new BoundSql(sql, List.of(query, query, topK), List.of());
    }

    /** 待执行 SQL 及其绑定参数；params 的顺序与 SQL 中 ? 的出现顺序严格一致。 */
    record BoundSql(String sql, List<Object> params, List<String> terms) {
    }
    
    private List<RagResult.ChunkResult> convertToChunkResults(List<Map<String, Object>> rows) {
        List<RagResult.ChunkResult> results = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            RagResult.ChunkResult cr = new RagResult.ChunkResult();
            cr.setChunkId(row.get("id") != null ? row.get("id").toString() : "");
            cr.setContent((String) row.get("content"));
            cr.setKeywordScore(((Number) row.get("score")).doubleValue());
            
            // 从 metadata 中提取 documentName 和 chunkIndex
            Object metadataObj = row.get("metadata");
            if (metadataObj instanceof org.postgresql.util.PGobject) {
                try {
                    String metadataJson = ((org.postgresql.util.PGobject) metadataObj).getValue();
                    com.fasterxml.jackson.databind.JsonNode jsonNode = 
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree(metadataJson);
                    
                    // 提取 documentName
                    if (jsonNode.has("documentName")) {
                        cr.setDocumentName(jsonNode.get("documentName").asText());
                    } else {
                        cr.setDocumentName("未知");
                    }
                    
                    // 提取 chunkIndex
                    if (jsonNode.has("chunkIndex")) {
                        cr.setChunkIndex(jsonNode.get("chunkIndex").asInt());
                    }
                    
                    // 提取 documentId
                    if (jsonNode.has("documentId")) {
                        cr.setDocumentId(jsonNode.get("documentId").asLong());
                    }
                } catch (Exception e) {
                    log.warn("解析 metadata JSON 失败：{}", e.getMessage());
                    cr.setDocumentName("未知");
                }
            } else if (metadataObj != null) {
                // 非 PGobject 情况（理论上不会发生，但做防御性处理）
                cr.setDocumentName("未知");
            } else {
                cr.setDocumentName("未知");
            }
            
            results.add(cr);
        }
        return results;
    }
}
