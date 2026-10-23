package com.company.rag.document.service;

import com.company.rag.document.entity.Document;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 文档解析服务
 */
public interface DocumentParseService {

    /**
     * 上传并解析文档
     */
    Document uploadAndParse(MultipartFile file, Long tenantId);

    /**
     * 解析文档内容为纯文本
     */
    String extractText(byte[] fileContent, String fileName);

    /**
     * 查询租户下所有文档列表
     */
    List<Document> listDocuments(Long tenantId);

    /**
     * 删除文档（删除向量数据 + chunk 记录 + 文档记录）
     *
     * @param id       文档 ID
     * @param tenantId 租户 ID
     */
    void deleteDocument(Long id, Long tenantId);

    /**
     * 下架文档：发布态 PUBLISHED → NONE，并清理向量数据（chunk 与文档记录保留）。
     *
     * <p>下架后文档回到可送审态，重新上架走既有送审 + 向量化流程。</p>
     *
     * @param id       文档 ID
     * @param tenantId 租户 ID
     * @param reason   下架理由（必填，由 Controller 层落审计）
     */
    void unpublishDocument(Long id, Long tenantId, String reason);

    /**
     * 文档详情（审批评审用）：元数据 + 前若干条 chunk 内容预览。
     *
     * @param id       文档 ID
     * @param tenantId 租户 ID（跨租户按不存在处理，不泄露他租户记录存在性）
     * @return 详情视图
     */
    DocumentDetail getDocumentDetail(Long id, Long tenantId);

    /**
     * 详情视图：文档元数据 + chunk 内容预览（截断后）。
     *
     * @param document     文档元数据
     * @param previewChunks 前 N 条 chunk 的截断文本，按 chunkIndex 升序
     */
    record DocumentDetail(Document document, List<String> previewChunks) {
    }
}
