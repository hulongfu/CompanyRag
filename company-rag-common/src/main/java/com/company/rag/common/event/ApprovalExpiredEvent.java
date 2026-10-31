package com.company.rag.common.event;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;

/**
 * 审批任务超时（EXPIRED）事件。
 *
 * <p>workflow 模块不得依赖 document（R1），故超时回写文档发布态经本事件解耦，由 web 侧监听。</p>
 */
@Getter
public class ApprovalExpiredEvent extends ApplicationEvent {

    private final Long documentId;
    private final Long tenantId;
    /** 超时的审批任务 ID（workflow_approval_task.id），仅用于日志追溯。 */
    private final Long approvalTaskId;
    /** 租户 schema：监听器据此恢复上下文，不依赖发布线程的 ThreadLocal。 */
    private final String schema;

    public ApprovalExpiredEvent(Object source, Long documentId, Long tenantId,
                                Long approvalTaskId, String schema) {
        super(source);
        this.documentId = documentId;
        this.tenantId = tenantId;
        this.approvalTaskId = approvalTaskId;
        this.schema = schema;
    }
}
