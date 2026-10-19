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
    private LocalDateTime decidedAt;
    private LocalDateTime createdAt;
}
