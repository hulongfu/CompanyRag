package com.company.rag.document.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 文档实体
 */
@Data
@TableName("rag_document")
public class Document {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String fileName;
    private String fileType;       // pdf / docx / doc / txt / md / html（解析走 Tika 自动识别）
    private Long fileSize;
    private String filePath;       // 存储路径
    private String title;
    private Integer chunkCount;    // 切分后的块数
    private Integer status;        // 0-待处理 1-已切分 2-已完成 -1-失败（权威口径见 sql/init.sql）
    /**
     * 发布审批状态（与 status 的 ETL 进度语义解耦）：NONE/PENDING_APPROVAL/PUBLISHING/PUBLISHED/REJECTED/EXPIRED。
     *
     * <p>updateStrategy = NEVER：框架层封死 updateById(整实体) 对本列的写入（ChunkStep/VectorizeStep 正是这种写法，
     * MP 默认 NOT_NULL 会静默覆写权威发布态）。唯一写入口是 DocumentPublishService 的 UpdateWrapper.set。</p>
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private String publishStatus;
    private String errorMsg;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
