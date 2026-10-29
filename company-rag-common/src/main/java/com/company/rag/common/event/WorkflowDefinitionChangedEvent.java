package com.company.rag.common.event;

import lombok.Getter;

/**
 * 工作流定义变更事件（创建/更新/删除/启停）。
 *
 * <p>两级失效的触发源：workflow 侧 {@code WorkflowGraphRegistry} 清图编译缓存，
 * rag 侧监听器失效当前租户 ReactAgent 实例。事件必须自带 tenantId——监听可能发生在
 * 非请求线程，不能依赖 TenantContext（ThreadLocal）现取。</p>
 */
@Getter
public class WorkflowDefinitionChangedEvent extends org.springframework.context.ApplicationEvent {

    public enum ChangeType { CREATED, UPDATED, DELETED, TOGGLED }

    private final Long tenantId;
    private final String graphId;
    private final ChangeType changeType;

    public WorkflowDefinitionChangedEvent(Object source, Long tenantId, String graphId, ChangeType changeType) {
        super(source);
        this.tenantId = tenantId;
        this.graphId = graphId;
        this.changeType = changeType;
    }
}
