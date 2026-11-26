package com.company.rag.workflow.service;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.company.rag.workflow.engine.WorkflowKeys;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 工作流执行结果：中断（等待审批）或完成。
 *
 * <p>访问器是 {@code interrupted()} 这类非 JavaBean 命名，Jackson 默认视为零可序列化属性；
 * 一旦经 HTTP 出口返回就会抛 {@code HttpMediaTypeNotAcceptableException}（runbook 6.1 第 11 条）。
 * 故用 {@link JsonProperty}/{@link JsonGetter} 显式声明 HTTP 属性，内部 Java 调用方不受影响。</p>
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

    @JsonProperty("interrupted")
    public boolean interrupted() {
        return interrupted;
    }

    @JsonProperty("instanceId")
    public Long instanceId() {
        return instanceId;
    }

    @JsonProperty("taskId")
    public Long taskId() {
        return taskId;
    }

    public Object output() {
        return output;
    }

    /**
     * output 的 HTTP 表示。{@code NodeOutput} 同样是框架的非 JavaBean 访问器类，直接序列化
     * 只会得到空对象；对调用方真正有价值的是 end 节点写进 {@code __final_output__} 的终稿文本
     * （与 {@code WorkflowTool}/{@code publishCompleted} 取的是同一个键）。中断场景 output
     * 存的是门节点名，按字符串原样输出。
     */
    @JsonGetter("output")
    public String outputForJson() {
        if (output instanceof NodeOutput out) {
            return out.state().value(WorkflowKeys.FINAL_OUTPUT).map(String::valueOf).orElse(null);
        }
        return output == null ? null : String.valueOf(output);
    }
}
