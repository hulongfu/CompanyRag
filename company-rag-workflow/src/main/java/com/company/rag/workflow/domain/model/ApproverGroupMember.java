package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 审批分组成员行。同一 (group_id, user_id) 由唯一索引兜住重复。 */
@Data
@TableName("approver_group_member")
public class ApproverGroupMember {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long tenantId;
    private Long groupId;
    private Long userId;
    private LocalDateTime createdAt;
}