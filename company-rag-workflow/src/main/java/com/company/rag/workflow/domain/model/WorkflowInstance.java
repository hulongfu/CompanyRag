package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("workflow_instance")
public class WorkflowInstance {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long tenantId;
    private String graphId;
    /** RUNNING / INTERRUPTED / COMPLETED / FAILED / EXPIRED */
    private String status;
    private String currentNode;
    private String interruptedAt;
    /** = "wf:{tenantId}:{instanceId}"，resume 寻址键（A3） */
    private String threadId;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
