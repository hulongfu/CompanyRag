package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审批分组（租户 schema 内表，组名只在本租户唯一）。
 *
 * <p>不携带任何角色语义（spec §1.4）：门禁只看分组归属，不看 {@code sys_user.role}。</p>
 */
@Data
@TableName("approver_group")
public class ApproverGroup {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long tenantId;
    private String name;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 列表页展示用，由 selectListWithMemberCount 的子查询填充，非表列。 */
    @TableField(exist = false)
    private Long memberCount;
}