package com.company.rag.web.controller;

import com.company.rag.common.annotation.AuditLog;
import com.company.rag.common.model.R;
import com.company.rag.document.pipeline.DocumentPageVO;
import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.document.pipeline.DocumentStatusVO;
import com.company.rag.document.pipeline.PipelineStatusVO;
import com.company.rag.document.service.DocumentParseService;
import com.company.rag.tenant.context.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

/**
 * 文档管理接口
 */
@RestController
@RequestMapping("/api/document")
@RequiredArgsConstructor
public class DocumentController {

    private final DocumentParseService documentParseService;
    private final DocumentPipelineService documentPipelineService;

    /**
     * 上传文档（admin 和 user 可操作，viewer 不可）
     * <p>仅完成落盘并提交异步管道，立即返回任务 ID；后续通过 /status/{taskId} 轮询结果。</p>
     */
    @PostMapping("/upload")
    @PreAuthorize("hasAnyRole('ADMIN', 'USER')")
    @AuditLog(actionType = "UPLOAD_DOCUMENT", targetType = "document",
              detail = "'上传文档：' + arg0.getOriginalFilename()", async = true)
    public R<UUID> upload(@RequestParam("file") MultipartFile file) {
        Long tenantId = requireTenantId();
        UUID taskId = documentPipelineService.submitUpload(file, tenantId);
        return R.ok(taskId);
    }

    /**
     * 查询文档管道任务状态（越权 taskId 返回成功但无数据，不泄露他租户记录）
     */
    @GetMapping("/status/{taskId}")
    @PreAuthorize("hasAnyRole('ADMIN', 'USER', 'VIEWER')")
    public R<PipelineStatusVO> status(@PathVariable UUID taskId) {
        Long tenantId = requireTenantId();
        PipelineStatusVO vo = documentPipelineService.getStatus(taskId, tenantId);
        applyErrorMsgPolicy(vo);
        return R.ok(vo);
    }

    /**
     * 文档管道失败补跑（仅 FAILED 状态可重跑，admin 和 user 可操作）
     */
    @PostMapping("/{taskId}/retry-step")
    @PreAuthorize("hasAnyRole('ADMIN', 'USER')")
    @AuditLog(actionType = "RETRY_DOCUMENT", targetType = "document", targetId = "#taskId",
              detail = "'重跑文档管道：' + #taskId")
    public R<Void> retryStep(@PathVariable UUID taskId) {
        Long tenantId = requireTenantId();
        documentPipelineService.retryStep(taskId, tenantId);
        return R.ok();
    }

    @GetMapping("/list")
    public R<List<DocumentStatusVO>> list() {
        Long tenantId = requireTenantId();
        List<DocumentStatusVO> result = documentPipelineService.listStatuses(tenantId);
        result.forEach(this::applyErrorMsgPolicy);
        return R.ok(result);
    }

    /**
     * 文档列表分页 + 筛选。保留 /list 不改动（admin 统计依赖其全量返回）。
     * 错误文案脱敏策略与 /list、/status 完全一致。
     */
    @GetMapping("/page")
    @PreAuthorize("hasAnyRole('ADMIN', 'USER', 'VIEWER')")
    public R<DocumentPageVO> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String pipelineStatus,
            @RequestParam(required = false) String publishStatus) {
        Long tenantId = requireTenantId();
        DocumentPageVO result = documentPipelineService.pageStatuses(
                tenantId, page, size, keyword, pipelineStatus, publishStatus);
        result.getRecords().forEach(this::applyErrorMsgPolicy);
        return R.ok(result);
    }

    /**
     * 文档详情（含 chunk 内容预览，供审批评审）。全部认证角色可读：
     * 能进审批中心的人需要看正文才能评审；跨租户 ID 由 Service 统一按 404 处理。
     */
    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'USER', 'VIEWER')")
    public R<DocumentParseService.DocumentDetail> detail(@PathVariable Long id) {
        Long tenantId = requireTenantId();
        return R.ok(documentParseService.getDocumentDetail(id, tenantId));
    }

    /**
     * 删除文档（admin 和 user 可操作，viewer 不可）
     */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'USER')")
    @AuditLog(actionType = "DELETE_DOCUMENT", targetType = "document", targetId = "#id", detail = "'删除文档：ID=' + #id")
    public R<Void> delete(@PathVariable Long id) {
        Long tenantId = requireTenantId();
        documentParseService.deleteDocument(id, tenantId);
        return R.ok();
    }

    /**
     * 下架文档（仅 admin）：PUBLISHED → NONE，清理向量并失效检索缓存。
     * <p>下架影响全租户检索可见性，权限收到 ADMIN；理由必填并随审计落库，保证追责链完整。</p>
     */
    @PostMapping("/{id}/unpublish")
    @PreAuthorize("hasRole('ADMIN')")
    @AuditLog(actionType = "UNPUBLISH_DOCUMENT", targetType = "document", targetId = "#id",
              detail = "'下架文档：ID=' + #id + '，理由=' + #reason")
    public R<Void> unpublish(@PathVariable Long id, @RequestParam String reason) {
        Long tenantId = requireTenantId();
        documentParseService.unpublishDocument(id, tenantId, reason);
        return R.ok();
    }

    /**
     * 租户上下文缺失时直接拒绝（fail-closed）。
     * <p>此前回落 tenantId=1 会让漏传 X-Tenant-Id 的请求静默读写 1 号租户数据，
     * 属跨租户风险；与 ChatController / EvalController 的既有策略保持一致。</p>
     */
    /**
     * VIEWER 不下发原始异常文本（常含类名/内部路径），只保留 errorStep 表达失败阶段；
     * ADMIN/USER 下发 120 字符摘要。原始文本仍落库供排障。
     * /list 无 @PreAuthorize、/status 显式允许 VIEWER，故两端点统一走这里。
     */
    private boolean isViewer() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_VIEWER".equals(a.getAuthority()));
    }

    private String truncateError(String s) {
        if (s == null) return null;
        return s.length() <= 120 ? s : s.substring(0, 119) + "…";
    }

    private void applyErrorMsgPolicy(DocumentStatusVO vo) {
        if (vo == null) return;
        vo.setErrorMsg(isViewer() ? null : truncateError(vo.getErrorMsg()));
    }

    private void applyErrorMsgPolicy(PipelineStatusVO vo) {
        if (vo == null) return;
        vo.setErrorMsg(isViewer() ? null : truncateError(vo.getErrorMsg()));
    }

    private Long requireTenantId() {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new IllegalArgumentException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
        return tenantId;
    }
}
