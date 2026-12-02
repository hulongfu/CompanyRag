package com.company.rag.document.service.impl;

import com.company.rag.common.event.DocumentEvent;
import com.company.rag.common.event.DocumentEventType;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.entity.Document;
import com.company.rag.document.entity.DocumentChunk;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.pipeline.DocumentPipelineState;
import com.company.rag.document.pipeline.DocumentPipelineStateMapper;
import com.company.rag.document.pipeline.PipelineStatus;
import com.company.rag.document.service.DocumentParseService;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.document.splitter.DocumentSplitter;
import com.company.rag.document.splitter.SplitStrategy;
import com.company.rag.tenant.context.TenantSqlHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.apache.tika.exception.TikaException;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 文档处理服务完整实现
 * 
 * 完整流程：
 * 1. 文档上传 → 保存文档元数据到数据库
 * 2. 文本提取 → Apache Tika 解析
 * 3. 智能切分 → 语义切分策略
 * 4. 向量化 → Embedding 模型
 * 5. 向量存储 → PGVector
 * 6. 切分块元数据保存 → doc_chunk 表
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentParseServiceImpl implements DocumentParseService {

    private static final Tika tika = new Tika();
    /** PUBLISHING 不放行时的 409 文案：三个不放行分支共用，逐字沿用改造前原文（spec §5.1） */
    private static final String PUBLISHING_DELETE_DENIED =
            "文档正在向量化上架中（PUBLISHING），不允许删除；请稍后重试";
    private final VectorStore vectorStore;
    private final List<DocumentSplitter> splitters;
    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper chunkMapper;
    private final JdbcTemplate jdbcTemplate;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    /** 发布态唯一读源（删除保护只读 currentPublishStatus，不写发布态） */
    private final DocumentPublishService publishService;
    /** 生效失败放行判据的唯一读源：只读 document_pipeline_state，不写管道状态（spec §3.3） */
    private final DocumentPipelineStateMapper stateMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Document uploadAndParse(MultipartFile file, Long tenantId) {
        Document doc = new Document();
        doc.setTenantId(tenantId);
        doc.setFileName(file.getOriginalFilename());
        doc.setFileSize(file.getSize());
        doc.setStatus(0); // 待处理

        String originalName = file.getOriginalFilename();
        if (originalName != null && originalName.contains(".")) {
            doc.setFileType(originalName.substring(originalName.lastIndexOf(".") + 1).toLowerCase());
        }

        try {
            log.info("0. 先保存文档记录，获取自增 ID");
            documentMapper.insert(doc);

            log.info("1. 提取文本");
            byte[] content = file.getBytes();
            String text = extractText(content, originalName);

            log.info("2. 智能切分");
            List<DocumentChunk> chunks = splitDocument(text, doc, SplitStrategy.SEMANTIC_CHUNK);
            doc.setChunkCount(chunks.size());
            doc.setStatus(1); // 已切分

            log.info("3. 保存切分块到数据库");
            for (DocumentChunk chunk : chunks) {
                chunkMapper.insert(chunk);
            }

            log.info("4. 向量化并存储到 PGVector");
            vectorizeAndStore(chunks, doc.getId(), doc.getFileName(), tenantId);
            doc.setStatus(2); // 已向量化

            log.info("5. 更新文档状态");
            documentMapper.updateById(doc);

            log.info("文档处理完成 | documentId={} | chunks={}", doc.getId(), chunks.size());

        } catch (Exception e) {
            log.error("文档处理失败：{}", e.getMessage(), e);
            doc.setStatus(-1); // 失败
            doc.setErrorMsg(e.getMessage());
            // 尝试更新失败状态
            try { documentMapper.updateById(doc); } catch (Exception ignored) {}
        }

        // 发布文档事件触发缓存失效
        eventPublisher.publishEvent(new DocumentEvent(this, tenantId, doc.getId(), DocumentEventType.ADDED));
        return doc;
    }

    @Override
    public String extractText(byte[] fileContent, String fileName) {
        try {
            // Tika 自动检测文件类型并提取文本
            String text = tika.parseToString(new java.io.ByteArrayInputStream(fileContent));
            
            // 诊断日志：记录提取的文本长度
            log.info("文本提取完成 | 文件名={} | 原始文件大小={} bytes | 提取文本长度={} characters", 
                    fileName, fileContent.length, text.length());
            
            // 对于 TXT 文件，检查是否可能截断
            if (fileName != null && fileName.toLowerCase().endsWith(".txt")) {
                // 计算提取率（文本长度/文件大小），TXT 文件通常提取率应该在 80% 以上
                // 因为 TXT 是纯文本，提取后长度应该接近原始大小（考虑编码转换）
                double extractRate = fileContent.length > 0 ? (double) text.length() / fileContent.length : 0;
                
                // 如果提取率过低，可能是编码问题导致截断
                if (extractRate < 0.8) {
                    log.warn("检测到 TXT 文件可能未完全提取 | 文件大小={} bytes | 文本长度={} characters | 提取率={:.2%} | 尝试使用 UTF-8 直接读取", 
                            fileContent.length, text.length(), extractRate);
                    
                    // 尝试使用 UTF-8 直接读取
                    try {
                        String utf8Text = new String(fileContent, java.nio.charset.StandardCharsets.UTF_8);
                        if (utf8Text.length() > text.length()) {
                            log.info("UTF-8 直接读取成功 | 长度={} characters | 提取率={:.2%}，使用 UTF-8 结果", 
                                    utf8Text.length(), (double) utf8Text.length() / fileContent.length);
                            return utf8Text;
                        } else {
                            log.info("UTF-8 直接读取未改善结果 | UTF-8 长度={} characters", utf8Text.length());
                        }
                    } catch (Exception e) {
                        log.warn("UTF-8 直接读取失败，使用 Tika 结果", e);
                    }
                }
            }
            
            return text;
        } catch (TikaException | IOException e) {
            log.error("文档解析失败：{}", fileName, e);
            throw new RuntimeException("文档解析失败：" + e.getMessage());
        }
    }

    @Override
    public List<Document> listDocuments(Long tenantId) {
        return documentMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<Document>()
                .eq("tenant_id", tenantId)
                .orderByDesc("create_time")
        );
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteDocument(Long id, Long tenantId) {
        // 删除保护（§6.1）：只读 publish_status 权威源，不掺 ETL 的 status。
        // PUBLISHING 默认禁删——向量化跑到一半被删，后置段拿不到 state 会留下半套向量数据；
        // 唯一例外是「管道已全部终态且最新一条 FAILED」，此时不存在在途执行体（见下方分支）。
        String publishStatus = publishService.currentPublishStatus(id, tenantId);
        // 文档不存在或不属于当前租户：currentPublishStatus 契约返回 null（DocumentPublishService:54）。
        // null 不命中下方任何常量 equals，会静默跳过全部删除保护并走完删除流程（D5），
        // 故必须在此显式拦截，与 getDocumentDetail 的跨租户 404 口径对齐、不泄露他租户记录是否存在。
        if (publishStatus == null) {
            throw new BizException(404, "文档不存在：ID=" + id);
        }
        if (DocumentPublishService.PUBLISHED.equals(publishStatus)) {
            throw new BizException(409, "文档当前发布态为 PUBLISHED（已上架），不允许删除；请先在文档列表「下架」后再删除");
        }
        if (DocumentPublishService.PUBLISHING.equals(publishStatus)) {
            // 生效失败（管道已落 FAILED）时 PUBLISHING 只是诊断标记而非执行态，无任何出口可迁移走，
            // 无条件禁删等于只能改库；仅当能证明「无在途执行体」时放行（spec §3）。
            DocumentPipelineState failed = requireTerminatedPipelineForDelete(id, tenantId);
            log.warn("生效失败文档放行删除（绕过 PUBLISHING 禁删护栏） | documentId={} | tenantId={} | taskId={} | errorStep={} | errorMsg={}",
                    id, tenantId, failed.getTaskId(), failed.getErrorStep(), failed.getErrorMsg());
        }
        if (DocumentPublishService.PENDING_APPROVAL.equals(publishStatus)) {
            throw new BizException(409, "文档存在在途发布审批单（PENDING_APPROVAL），不允许删除；请先在审批中心处理（通过/拒绝）");
        }
        if (DocumentPublishService.EXPIRED.equals(publishStatus)) {
            throw new BizException(409, "文档审批已过期（EXPIRED），不允许删除；请重新送审后在审批中心处理");
        }

        // 1. 删除向量数据（vector_store 表的 metadata 中存了 documentId）
        deleteVectors(id, tenantId);

        // 2. 删除 chunk 记录
        int deletedChunks = chunkMapper.delete(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DocumentChunk>()
                .eq("document_id", id)
        );
        log.info("删除 chunk 记录 | documentId={} | count={}", id, deletedChunks);

        // 3. 删除文档记录
        documentMapper.deleteById(id);
        log.info("删除文档记录 | documentId={}", id);

        // 4. 清理该文档全部管道记录：生效失败放行路径与「下架 → 删除」路径的孤儿行都在此收敛（spec §4.1/§4.4）。
        //    必须在 deleteById 之后：state 删除失败则整事务回滚，文档还在、可重试；反之会留下「文档在、管道记录没了」
        //    且无法通过重跑恢复的更坏状态。
        int deletedStates = stateMapper.delete(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DocumentPipelineState>()
                .eq("document_id", id)
                .eq("tenant_id", tenantId)
        );
        log.info("删除管道记录 | documentId={} | tenantId={} | count={}", id, tenantId, deletedStates);
        // 发布文档事件触发缓存失效
        eventPublisher.publishEvent(new DocumentEvent(this, tenantId, id, DocumentEventType.DELETED));
    }

    /**
     * PUBLISHING 守卫的终态例外（spec §3）：仅当该文档的管道行「全部终态 + 最新一条 FAILED」时放行。
     *
     * <p>判据刻意不用 {@link PipelineStatus#isTerminal()} 直接放行——SUCCESS + PUBLISHING 是启动补偿的
     * 悬空对账场景（DocumentPipelineCompensation 的候选 SQL），放行会破坏对账链。</p>
     *
     * <p>存在性判定而非「取最新一条」：表上无 document_id 唯一约束，展示口径取错行只是显示不准，
     * 守卫取错行是放行一次不该放行的删除。</p>
     *
     * @return 那条 FAILED 行，供调用方打 warn 日志
     */
    private DocumentPipelineState requireTerminatedPipelineForDelete(Long id, Long tenantId) {
        List<DocumentPipelineState> rows = stateMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DocumentPipelineState>()
                        .eq("document_id", id)
                        .eq("tenant_id", tenantId));
        if (rows.isEmpty()) {
            // 无 state 行即无证据证明「没在跑」，按保守侧拒绝（spec §9 风险 1）
            throw new BizException(409, PUBLISHING_DELETE_DENIED);
        }
        DocumentPipelineState latest = null;
        for (DocumentPipelineState row : rows) {
            if (!isTerminalPipelineStatus(row.getStatus())) {
                throw new BizException(409, PUBLISHING_DELETE_DENIED);   // 确有在途执行体（含 status 非法）
            }
            if (latest == null || isNewerPipelineRow(row, latest)) {
                latest = row;
            }
        }
        if (!PipelineStatus.FAILED.name().equals(latest.getStatus())) {
            throw new BizException(409, PUBLISHING_DELETE_DENIED);       // SUCCESS + PUBLISHING 属悬空对账
        }
        return latest;
    }

    /** status 为 null 或非枚举名时按非终态处理（fail-closed），绝不让 valueOf 的异常逃成 500 */
    private static boolean isTerminalPipelineStatus(String status) {
        if (status == null) {
            return false;
        }
        try {
            return PipelineStatus.valueOf(status).isTerminal();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * create_time 最大者；null 视为最旧（DB 侧该列 NOT NULL DEFAULT now()，仅测试可能为 null）。
     * 并列时取先遇到的那条：两行都是终态即无在途执行体，放行与否只影响 SUCCESS/FAILED 的区分，不影响安全性。
     */
    private static boolean isNewerPipelineRow(DocumentPipelineState candidate, DocumentPipelineState current) {
        LocalDateTime candidateTime = candidate.getCreateTime();
        if (candidateTime == null) {
            return false;
        }
        LocalDateTime currentTime = current.getCreateTime();
        return currentTime == null || candidateTime.isAfter(currentTime);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void unpublishDocument(Long id, Long tenantId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BizException(400, "下架理由不能为空");
        }
        // CAS PUBLISHED → NONE 并发 UPDATED 事件失效检索缓存；非 PUBLISHED 态由状态机拒绝
        publishService.markUnpublished(id, tenantId);
        // 下架即删向量（chunk 与文档记录保留）：重新上架走既有送审 + 向量化流程
        deleteVectors(id, tenantId);
        log.info("文档下架完成 | documentId={} | tenantId={} | reason={}", id, tenantId, reason);
    }

    @Override
    public DocumentDetail getDocumentDetail(Long id, Long tenantId) {
        // 租户条件必须进查询：跨租户 ID 探测统一按 404 处理，不泄露他租户记录是否存在
        Document doc = documentMapper.selectOne(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<Document>()
                .eq("id", id)
                .eq("tenant_id", tenantId)
        );
        if (doc == null) {
            throw new BizException(404, "文档不存在：ID=" + id);
        }
        List<DocumentChunk> chunks = chunkMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DocumentChunk>()
                .eq("document_id", id)
                .eq("tenant_id", tenantId)
                .orderByAsc("chunk_index")
                .last("LIMIT " + PREVIEW_CHUNK_LIMIT)
        );
        List<String> preview = chunks.stream()
                .map(c -> truncatePreview(c.getContent()))
                .toList();
        return new DocumentDetail(doc, preview);
    }

    /** 审批评审预览：最多取前 N 条 chunk，单条截断到 PREVIEW_CHUNK_CHARS 字符，避免整篇正文外泄 */
    private static final int PREVIEW_CHUNK_LIMIT = 10;
    private static final int PREVIEW_CHUNK_CHARS = 1000;

    private static String truncatePreview(String content) {
        if (content == null) {
            return "";
        }
        return content.length() <= PREVIEW_CHUNK_CHARS
                ? content
                : content.substring(0, PREVIEW_CHUNK_CHARS) + "…";
    }

    /**
     * 删除文档在 vector_store 中的全部向量。
     * 使用 TenantSqlHelper 拼接 schema，确保租户隔离；
     * 双保险：schema 限定 + tenantId 过滤，防止误删其他租户数据。
     */
    private void deleteVectors(Long id, Long tenantId) {
        String schema = TenantSqlHelper.requireSchema();
        String table = TenantSqlHelper.getQualifiedTableName(schema, "vector_store");
        String sql = "DELETE FROM " + table + " WHERE metadata->>'documentId' = ? AND metadata->>'tenantId' = ?";
        int deletedVectors = jdbcTemplate.update(sql, String.valueOf(id), String.valueOf(tenantId));
        log.info("删除向量数据 | documentId={} | tenantId={} | count={}", id, tenantId, deletedVectors);
    }

    /**
     * 文档切分
     */
    private List<DocumentChunk> splitDocument(String text, Document doc, SplitStrategy strategy) {
        // 选择切分策略
        DocumentSplitter splitter = splitters.stream()
                .filter(s -> s.getStrategy() == strategy)
                .findFirst()
                .orElse(splitters.get(0)); // 默认使用第一个策略

        // 执行切分
        int chunkSize = 512; // 默认 chunk 大小
        int overlap = 64; // 默认重叠大小
        List<DocumentChunk> chunks = splitter.split(text, chunkSize, overlap);

        // 设置文档关联
        for (DocumentChunk chunk : chunks) {
            chunk.setDocumentId(doc.getId());
            chunk.setTenantId(doc.getTenantId());
        }

        return chunks;
    }

    /**
     * 向量化并存储到 PGVector
     * 
     * 注意：Spring AI 的 PgVectorStore 要求 Document ID 必须是 UUID 格式
     * chunk.getId() 是数据库自增 ID，仅用于数据库内部关联查询
     * 向量化时使用 UUID.randomUUID() 生成独立的向量存储 ID
     */
    private void vectorizeAndStore(List<DocumentChunk> chunks, Long documentId, String documentName, Long tenantId) {
        List<org.springframework.ai.document.Document> aiDocuments = new ArrayList<>();

        for (DocumentChunk chunk : chunks) {
            // 构建元数据，包含文档名称便于检索时展示来源
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("documentId", documentId);
            metadata.put("tenantId", tenantId);
            metadata.put("documentName", documentName != null ? documentName : "未知");
            metadata.put("chunkIndex", chunk.getChunkIndex());
            metadata.put("chunkId", chunk.getId());

            // 创建 Spring AI Document
            // 注意：必须使用 UUID 格式，因为 Spring AI 的 PgVectorStore 要求 ID 符合 UUID 规范
            // chunk.getId() 是数据库自增 ID，仅用于数据库内部关联，不直接用于向量存储 ID
            org.springframework.ai.document.Document aiDoc = new org.springframework.ai.document.Document(
                UUID.randomUUID().toString(),  // 生成 UUID 作为向量存储 ID
                chunk.getContent(),
                metadata
            );
            aiDocuments.add(aiDoc);
        }

        // 批量向量化并存储
        vectorStore.add(aiDocuments);
        log.info("向量化存储完成 | documentId={} | count={}", documentId, aiDocuments.size());
    }
}