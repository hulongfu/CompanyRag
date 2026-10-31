package com.company.rag.web.controller;

import com.company.rag.common.annotation.AuditLog;
import com.company.rag.common.exception.BizException;
import com.company.rag.common.model.R;
import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.web.workflow.DocPublishSubmitGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 文档发布审批接口：业务侧接入通用工作流底座的触发入口。
 *
 * <p>审批动作本身复用底座现成的 {@code /api/approvals}（列表/通过/拒绝/重试），此处只负责发起流程。</p>
 */
@RestController
@RequestMapping("/api/document")
@RequiredArgsConstructor
public class DocPublishApprovalController {

    /** 送审公共校验（与自动触发监听器共用） */
    private final DocPublishSubmitGuard submitGuard;
    /** 按 documentId 反查管道任务 ID（后置段续跑键） */
    private final DocumentPipelineService pipelineService;

    /**
     * 提交文档发布审批：启动 doc-publish-approval 图，流程会在审批门前挂起等待人工决策。
     *
     * <p>必须在带租户上下文的请求线程调用（底座的 start 对缺失租户 fail-fast），
     * 故此处不像查询接口那样给 tenantId 兜底默认值——缺 schema 会让 checkpoint 落到错误 schema。</p>
     */
    @PostMapping("/{id}/publish-approval")
    @PreAuthorize("hasAnyRole('ADMIN', 'USER')")
    @AuditLog(actionType = "SUBMIT_PUBLISH_APPROVAL", targetType = "document", targetId = "#id",
              detail = "'提交发布审批：ID=' + #id")
    public R<Map<String, Object>> submitPublishApproval(@PathVariable Long id) {
        Long tenantId = TenantContext.getTenantId();
        String schema = TenantContext.getSchema();
        if (tenantId == null || schema == null || schema.isBlank()) {
            throw BizException.forbidden("缺少租户上下文，无法发起发布审批");
        }
        // 送审入口需要管道任务 ID：审批通过后置段以它为唯一续跑键
        UUID taskId = pipelineService.findTaskIdByDocumentId(id, tenantId);
        if (taskId == null) {
            throw new BizException("文档尚无管道任务记录，无法发起发布审批: " + id);
        }
        DocPublishSubmitGuard.SubmitOutcome outcome = submitGuard.submit(id, tenantId, taskId);
        Map<String, Object> data = new HashMap<>();
        data.put("started", outcome.started());
        data.put("instanceId", outcome.instanceId());
        data.put("approvalTaskId", outcome.approvalTaskId());
        // 权威源读回，不再硬编码字符串
        data.put("publishStatus", outcome.publishStatus());
        return R.ok(data);
    }
}
