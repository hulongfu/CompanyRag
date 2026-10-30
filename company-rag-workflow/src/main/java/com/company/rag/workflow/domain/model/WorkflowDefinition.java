package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 租户自建工作流定义（workflow_definition 表；租户隔离靠 RLS，实体不冗余 tenantId 查询条件） */
@Data
@TableName("workflow_definition")
public class WorkflowDefinition {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String graphId;
    private String name;
    private String description;
    /** LLM 选流程的 JSON Schema（工具 parameters 直接来源） */
    private String inputSchema;
    /** GraphSpec 的 JSON 序列化 */
    private String specJson;
    /** ENABLED / DISABLED */
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
