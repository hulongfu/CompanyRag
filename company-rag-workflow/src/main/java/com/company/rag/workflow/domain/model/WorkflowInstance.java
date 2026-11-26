package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("workflow_instance")
public class WorkflowInstance {

    /** 主键由 {@code WorkflowInstanceMapper.nextInstanceId()} 预取序列后显式赋值（见 IdType 说明） */
    @TableId(type = IdType.INPUT)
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
    /** 发起人会话（Agent 发起时落库，审批终态回写定位；非 Agent 发起为 null） */
    private String originSessionId;
    /** 发起人用户 ID */
    private Long originUserId;
    /** 客户端幂等键（§38 第 11 条）；未携带幂等键启动时为 null，部分唯一索引不约束 NULL */
    private String idempotencyKey;
}
