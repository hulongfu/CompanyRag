package com.company.rag.common.event;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;

import java.util.UUID;

/**
 * 文档前置段（解析→切分→落库）就绪事件：管道完成入库段后发布。
 *
 * <p>仅表达「chunk 已就绪、可以进入发布流程」，是否真的送审由消费方按
 * {@code publish.approval.enabled} 与发布态白名单决定，故本事件不含任何审批语义。</p>
 *
 * <p>由 document 模块在管道 worker 线程内发布，消耗方（web 层）收到后以此为起点
 * 启动发布审批工作流。通过事件解耦，避免 document 反向依赖 workflow
 * （对齐 R1：common → tenant/document → rag → agent → web → bootstrap）。</p>
 */
@Getter
public class DocumentChunkReadyEvent extends ApplicationEvent {

    /** 管道任务 ID：后置段（审批通过后的向量化）以此为唯一续跑键。 */
    private final UUID taskId;
    private final Long documentId;
    private final Long tenantId;
    private final String fileName;
    /** 期望落库的租户 schema 名（供 web 侧构造 TenantContextSnapshot 恢复上下文）。 */
    private final String schema;

    public DocumentChunkReadyEvent(Object source, UUID taskId, Long documentId, Long tenantId,
                                   String fileName, String schema) {
        super(source);
        this.taskId = taskId;
        this.documentId = documentId;
        this.tenantId = tenantId;
        this.fileName = fileName;
        this.schema = schema;
    }
}
