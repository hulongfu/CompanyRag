package com.company.rag.workflow.controller;

import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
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

    @PostMapping("/{graphId}/start")
    public WorkflowResult start(@PathVariable String graphId,
                                @RequestBody(required = false) Map<String, Object> initState) {
        return instanceService.start(graphId, initState == null ? Map.of() : initState);
    }

    @GetMapping("/{instanceId}")
    public Map<String, Object> status(@PathVariable Long instanceId) {
        return instanceService.getStatus(instanceId);
    }
}
