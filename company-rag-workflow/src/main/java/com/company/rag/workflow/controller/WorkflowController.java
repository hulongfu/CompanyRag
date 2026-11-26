package com.company.rag.workflow.controller;

import com.company.rag.common.model.R;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 工作流实例控制器：启动工作流（命中人工门则返回中断信息）、查询实例状态。
 */
@RestController
@RequestMapping("/api/workflow")
public class WorkflowController {

    private final WorkflowInstanceService instanceService;

    public WorkflowController(WorkflowInstanceService instanceService) {
        this.instanceService = instanceService;
    }

    /**
     * 启动工作流。返回 {@code R<WorkflowResult>}（铁律 R4）：此前直接返回裸 WorkflowResult，
     * Jackson 无法序列化非 JavaBean 访问器导致 HTTP 406/500，而实例落库等副作用已经发生
     * （runbook 6.1 第 11 条）。
     *
     * <p>{@code X-Idempotency-Key} 为可选幂等键：客户端因超时/断连重试同一提交时携带同一个键，
     * 服务端不会重复创建实例。详见 {@link WorkflowInstanceService#start(String, Map, String)}。</p>
     */
    @PostMapping("/{graphId}/start")
    public R<WorkflowResult> start(@PathVariable String graphId,
                                   @RequestBody(required = false) Map<String, Object> initState,
                                   @RequestHeader(value = "X-Idempotency-Key", required = false)
                                   String idempotencyKey) {
        return R.ok(instanceService.start(graphId, initState == null ? Map.of() : initState, idempotencyKey));
    }

    @GetMapping("/{instanceId}")
    public Map<String, Object> status(@PathVariable Long instanceId) {
        return instanceService.getStatus(instanceId);
    }
}
