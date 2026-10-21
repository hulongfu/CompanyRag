package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("workflow_approval_task")
public class WorkflowApprovalTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long tenantId;
    private Long instanceId;
    private String nodeId;
    private String approverRole;
    /** PENDING / APPROVED / REJECTED / EXPIRED */
    private String status;
    private String payloadJson;
    /** 审批理由（拒绝时必填，供历史审计） */
    private String decisionReason;
    /** 关联业务文档 ID（发布审批场景由图状态透传；通用流程可空） */
    private Long documentId;
    private LocalDateTime decidedAt;
    private LocalDateTime createdAt;
}
