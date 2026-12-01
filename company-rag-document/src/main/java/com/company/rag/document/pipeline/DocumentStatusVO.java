package com.company.rag.document.pipeline;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 文档列表状态视图（下行给前端渲染状态列与进度）。
 *
 * <p>显式字段清单，不直出 {@code Document}：剔除 filePath（上传临时文件绝对路径）等内部字段。
 * 两个状态口径并存：{@code status} 是 ETL 粗粒度（0/1/2/-1，仅供调试），
 * {@code pipelineStatus} 是分步状态机（PARSING/CHUNKING/…/SUCCESS/FAILED），
 * {@code publishStatus} 是发布审批权威态。前端按 publishStatus → pipelineStatus 优先级映射。</p>
 */
@Data
public class DocumentStatusVO {
    private Long id;
    private String fileName;
    private String fileType;
    private Long fileSize;
    private Integer chunkCount;
    /** 发布审批权威态：NONE/PENDING_APPROVAL/PUBLISHING/PUBLISHED/REJECTED/EXPIRED */
    private String publishStatus;
    /** ETL 粗粒度：0-待处理 1-已切分 2-已完成 -1-失败（审批终态由装配层回落为 -1） */
    private Integer status;
    private UUID taskId;
    private String pipelineStatus;
    private String step;
    private String errorStep;
    private String errorMsg;
    private Integer retryCount;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
