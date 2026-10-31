package com.company.rag.workflow.service;

/**
 * 工作流执行结果：中断（等待审批）或完成。
 */
public class WorkflowResult {

    private final boolean interrupted;
    private final Long instanceId;
    private final Long taskId;
    private final Object output;

    private WorkflowResult(boolean interrupted, Long instanceId, Long taskId, Object output) {
        this.interrupted = interrupted;
        this.instanceId = instanceId;
        this.taskId = taskId;
        this.output = output;
    }

    public static WorkflowResult interrupted(Long instanceId, String node, Long taskId) {
        return new WorkflowResult(true, instanceId, taskId, node);
    }

    public static WorkflowResult completed(Long instanceId, Object output) {
        return new WorkflowResult(false, instanceId, null, output);
    }

    public boolean interrupted() {
        return interrupted;
    }

    public Long instanceId() {
        return instanceId;
    }

    public Long taskId() {
        return taskId;
    }

    public Object output() {
        return output;
    }
}
