package com.company.rag.workflow.controller;

import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.service.WorkflowApprovalService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 审批控制器：列出待办、通过/拒绝（两段式+补偿）、resume 重试。
 *
 * <p>鉴权（遗留②）：类级 {@code @PreAuthorize(hasAnyRole('ADMIN','USER'))} 对齐仓库惯例
 * （viewer 只读不可评）；方法内 Service 层再做 task 级 approverRole 校验（fail-closed）。</p>
 */
@RestController
@PreAuthorize("hasAnyRole('ADMIN','USER')")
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

    /**
     * resume 失败重试。decision 默认 false 是 fail-closed：
     * 宁可让审批人多点一次「通过」，也绝不因重试把拒绝翻成通过。
     */
    @PostMapping("/{id}/resume-retry")
    public WorkflowApprovalService.ApproveResult resumeRetry(@PathVariable Long id,
                                                            @RequestParam(defaultValue = "false") boolean decision) {
        return approvalService.resumeRetry(id, decision);
    }
}
