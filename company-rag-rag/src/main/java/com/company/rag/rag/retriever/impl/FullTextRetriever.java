package com.company.rag.rag.retriever.impl;

import com.company.rag.common.exception.BizException;
import com.company.rag.rag.config.KeywordSearchProperties;
import com.company.rag.rag.model.RagResult;
import com.company.rag.tenant.context.TenantSqlHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.postgresql.util.PGobject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 全文检索器（PostgreSQL tsvector）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FullTextRetriever {
    
    private final JdbcTemplate jdbcTemplate;

    private final KeywordSearchProperties keywordProperties;

    /**
     * 全文检索
     * @param query 查询文本
     * @param topK 返回数量
     * @return 检索结果
     */
    public List<RagResult.ChunkResult> retrieve(String query, int topK) {
        // 获取租户 schema 并拼接表名，确保租户隔离
        String schema = TenantSqlHelper.requireSchema();
        String table = TenantSqlHelper.getQualifiedTableName(schema, "vector_store");

        BoundSql bound = buildSearchSql(table, query, topK);
        List<Map<String, Object>> rows =
                jdbcTemplate.queryForList(bound.sql(), bound.params().toArray());
        return convertToChunkResults(rows);
    }

    /**
     * 组装全文检索 SQL：含中文词走 ILIKE 子串召回，否则走原 to_tsquery 路径。
     *
     * <p>包级可见以便单测直接断言分支与参数，无需 mock JdbcTemplate 的 varargs；
     * table 由形参传入，使单测无需准备租户上下文。</p>
     */
    BoundSql buildSearchSql(String table, String query, int topK) {
        List<String> terms = keywordProperties.isEnabled()
                ? KeywordExtractor.extract(query, keywordProperties.getMaxTerms())
                : List.of();

        // 含中文词时必须改道：simple 配置不分中文词，to_tsquery 对中文整句恒不命中
        if (KeywordExtractor.containsCjk(terms)) {
            return buildSubstringSql(table, terms, topK);
        }
        return buildTsQuerySql(table, query, topK);
    }

    /**
     * 中文子串召回：WHERE 用 ILIKE OR 扩大召回，打分按【命中词数】累加。
     *
     * <p>真机实测：该谓词不走 gin_trgm_ops 索引（走顺序扫描），故必须由
     * {@code rag.keyword.max-terms} 限制 OR 分支数；当前数据量级（单租户数百 chunk）成本可接受。</p>
     */
    private BoundSql buildSubstringSql(String table, List<String> terms, int topK) {
        String scoreExpr = terms.stream()
                .map(t -> "(content ILIKE ?)::int")
                .collect(Collectors.joining(" + "));
        String whereExpr = terms.stream()
                .map(t -> "content ILIKE ?")
                .collect(Collectors.joining(" OR "));

        // SQL 文本只含占位符，term 一律经参数绑定，零字符串拼接
        String sql = "SELECT id, content, metadata, " + scoreExpr + " AS score "
                + "FROM " + table + " "
                + "WHERE (" + whereExpr + ") "
                + "ORDER BY score DESC, id "
                + "LIMIT ?";

        // 参数顺序须与 ? 出现顺序严格一致：先 SELECT 打分组，再 WHERE 过滤组，最后 topK
        List<Object> params = new ArrayList<>();
        List<String> patterns = terms.stream().map(this::toLikePattern).toList();
        params.addAll(patterns);
        params.addAll(patterns);
        params.add(topK);
        return new BoundSql(sql, params, terms);
    }

    /** 原 tsquery 全文路径，英文/数字行为保持修复前逐字一致。 */
    private BoundSql buildTsQuerySql(String table, String query, int topK) {
        String tsQuery = buildTsQuery(query);
        String sql = "SELECT id, content, metadata, " +
                "ts_rank(content_tsv, to_tsquery('pg_catalog.simple', ?)) AS score " +
                "FROM " + table + " " +
                "WHERE content_tsv @@ to_tsquery('pg_catalog.simple', ?) " +
                "ORDER BY score DESC " +
                "LIMIT ?";
        return new BoundSql(sql, List.of(tsQuery, tsQuery, topK), List.of());
    }

    /**
     * 把关键词包成 ILIKE 模式，并转义 ILIKE 特殊字符。
     *
     * <p>转义顺序不可调整：必须先转义转义符本身，再转义通配符，否则 {@code \%} 会被二次转义破坏。</p>
     */
    String toLikePattern(String term) {
        String escaped = term.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    /** 待执行 SQL 及其绑定参数；params 的顺序与 SQL 中 ? 的出现顺序严格一致。 */
    record BoundSql(String sql, List<Object> params, List<String> terms) {
    }
    
    /**
     * 构建 PostgreSQL tsquery
     * 将用户查询转换为 tsquery 语法（& 连接，前缀匹配）
     * 
     * 注意：pg_catalog.simple 分词器对中文支持有限，这里采用简化策略：
     * - 英文单词：使用前缀匹配（word:*）
     * - 中文字符：直接使用原词（依赖 PostgreSQL 中文分词扩展或精确匹配）
     * - 多个词之间用 & 连接
     */
    private String buildTsQuery(String query) {
        if (query == null || query.trim().isEmpty()) {
            return "";
        }
        
        // 提取所有连续的字母数字序列作为英文词
        List<String> terms = new ArrayList<>();
        
        // 使用正则提取英文单词和数字
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("[a-zA-Z0-9]+");
        java.util.regex.Matcher matcher = pattern.matcher(query);
        
        int lastEnd = 0;
        while (matcher.find()) {
            // 添加英文词（前缀匹配）
            terms.add(matcher.group() + ":*");
            
            // 检查英文词之间的中文部分
            if (matcher.start() > lastEnd) {
                String chinesePart = query.substring(lastEnd, matcher.start()).trim();
                if (!chinesePart.isEmpty()) {
                    // 中文部分直接添加（精确匹配）
                    terms.add(escapeTsQuery(chinesePart));
                }
            }
            lastEnd = matcher.end();
        }
        
        // 添加剩余的中文部分
        if (lastEnd < query.length()) {
            String chinesePart = query.substring(lastEnd).trim();
            if (!chinesePart.isEmpty()) {
                terms.add(escapeTsQuery(chinesePart));
            }
        }
        
        // 如果没有提取到任何词，使用整个查询（精确匹配）
        if (terms.isEmpty()) {
            terms.add(escapeTsQuery(query.trim()));
        }
        
        return String.join(" & ", terms);
    }
    
    /**
     * 转义 tsquery 特殊字符
     * PostgreSQL tsquery 特殊字符：& | ! ( ) : * ' " \
     * 
     * 注意：如果输入包含空格，会分割成多个词并用 & 连接
     */
    private String escapeTsQuery(String term) {
        // 按空格分割成多个词（支持短语查询）
        String[] words = term.trim().split("\\s+");
        List<String> escapedWords = new ArrayList<>();
        
        for (String word : words) {
            if (!word.isEmpty()) {
                // 移除可能导致语法错误的特殊字符
                String escaped = word.replaceAll("[&|!()::*'\"\\\\]", " ").trim();
                if (!escaped.isEmpty()) {
                    escapedWords.add(escaped);
                }
            }
        }
        
        // 用 & 连接所有词
        return String.join(" & ", escapedWords);
    }
    
    private List<RagResult.ChunkResult> convertToChunkResults(List<Map<String, Object>> rows) {
        List<RagResult.ChunkResult> results = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            RagResult.ChunkResult cr = new RagResult.ChunkResult();
            cr.setChunkId(row.get("id") != null ? row.get("id").toString() : "");
            cr.setContent((String) row.get("content"));
            cr.setKeywordScore(((Number) row.get("score")).doubleValue());
            
            // 解析 metadata JSON：PostgreSQL 返回的是 PGobject，需要转换为 String
            Object metadataObj = row.get("metadata");
            String metadataJson = "{}";
            if (metadataObj instanceof PGobject) {
                try {
                    metadataJson = ((PGobject) metadataObj).getValue();
                } catch (Exception e) {
                    log.warn("解析 metadata 失败：{}", e.getMessage());
                }
            } else if (metadataObj != null) {
                metadataJson = metadataObj.toString();
            }
            
            // 从 metadata 中提取 documentName 和 chunkIndex
            if (!"{}".equals(metadataJson)) {
                try {
                    // 使用 Jackson 解析 JSON（Spring Boot 默认集成）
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
            } else {
                cr.setDocumentName("未知");
            }
            
            results.add(cr);
        }
        return results;
    }
}
