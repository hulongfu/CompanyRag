package com.company.rag.workflow.controller;

import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.service.WorkflowApprovalService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 审批控制器：列出待办、通过/拒绝（两段式+补偿）、resume 重试。
 */
@RestController
@RequestMapping("/api/approvals")
public class WorkflowApprovalController {

    private final WorkflowApprovalService approvalService;

    public WorkflowApprovalController(WorkflowApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @GetMapping
    public List<WorkflowApprovalTask> list(@RequestParam(required = false) String role) {
        return approvalService.listPending(role);
    }

    @PostMapping("/{id}/approve")
    public WorkflowApprovalService.ApproveResult approve(@PathVariable Long id,
                                                         @RequestParam(defaultValue = "true") boolean decision) {
        return approvalService.approve(id, decision);
    }

    @PostMapping("/{id}/reject")
    public WorkflowApprovalService.ApproveResult reject(@PathVariable Long id,
                                                        @RequestParam(required = false) String reason) {
        return approvalService.reject(id, reason);
    }

    @PostMapping("/{id}/resume-retry")
    public WorkflowApprovalService.ApproveResult resumeRetry(@PathVariable Long id) {
        return approvalService.resumeRetry(id);
    }
}
