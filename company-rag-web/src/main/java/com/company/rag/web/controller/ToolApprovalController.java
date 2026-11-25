package com.company.rag.web.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalRequestMapper;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.approve.ToolApprovalStatus;
import com.company.rag.common.model.R;
import com.company.rag.common.security.UserContext;
import com.company.rag.web.controller.dto.DecideRequest;
import com.company.rag.web.controller.dto.DecideResult;
import com.company.rag.web.controller.dto.ThreadDecision;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工具审批 Controller：pending / approve / deny / decide / decision。
 * 仿真 EvalController：按鉴权用户 + X-Tenant-Id 头隔离租户（铁律：租户 ID 仅取请求头）。
 *
 * <p>两条通道的决策入口不同，不可交叉调用：
 * <ul>
 *   <li>SYNC（{@code /{id}/approve}、{@code /{id}/deny}）：逐单决策，唤醒阻塞等待线程。</li>
 *   <li>GRAPH（{@code /decide}）：按 threadId 整批决策，缺单会让框架重新挂起并重复落单。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/tool-approval")
@RequiredArgsConstructor
public class ToolApprovalController {

    /**
     * threadId 白名单：{@code ag:{tenantId}:{UUID}}。
     * threadId 来自挂起帧、前端会原样回传，属可控输入；限定字符集避免异常值进入日志与 SQL 参数。
     */
    private static final Pattern THREAD_ID_PATTERN = Pattern.compile(
            "^ag:\\d{1,19}:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /** threadId 长度上限，与 DDL 的 thread_id VARCHAR(64) 对齐 */
    private static final int THREAD_ID_MAX_LENGTH = 64;

    /** API 决策词汇（前端契约），落库时映射为 DB 的 APPROVED / DENIED */
    private static final String API_DECISION_APPROVED = "APPROVED";
    private static final String API_DECISION_REJECTED = "REJECTED";

    private final ToolApprovalService toolApprovalService;
    private final ToolApprovalRequestMapper mapper;

    /**
     * 待审批列表（当前租户 + 当前用户 PENDING 单，含参数快照供复核）。
     *
     * @param mode 可选通道过滤（SYNC / GRAPH）；不传或空表示不过滤，保持旧前端行为不变
     */
    @GetMapping("/pending")
    @PreAuthorize("isAuthenticated()")
    public R<List<ToolApprovalRequest>> pending(
            @RequestParam(value = "mode", required = false) String mode,
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        Long tenantId = requireTenantId(headerTenantId);
        String normalizedMode = normalizeMode(mode);
        List<ToolApprovalRequest> list = mapper.selectList(new LambdaQueryWrapper<ToolApprovalRequest>()
                .eq(ToolApprovalRequest::getTenantId, tenantId)
                .eq(ToolApprovalRequest::getRequesterUserId, UserContext.getCurrentUserId())
                .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING)
                .eq(normalizedMode != null, ToolApprovalRequest::getApprovalMode, normalizedMode)
                .orderByDesc(ToolApprovalRequest::getRequestedAt));
        return R.ok(list);
    }

    /**
     * 批准（唤醒等待线程继续执行）。<b>仅限 SYNC 单</b>。
     * 防越权：仅当前租户 schema 内、由当前用户发起的单可被其批准。
     */
    @PostMapping("/{id}/approve")
    @PreAuthorize("isAuthenticated()")
    public R<Void> approve(@PathVariable Long id,
                           @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        Long tenantId = requireTenantId(headerTenantId);
        ToolApprovalRequest req = loadOwnedRequest(id, tenantId, "批准");
        if (req == null) {
            return R.fail("无权审批该请求：非当前租户/用户的审批单");
        }
        if (!isSyncMode(req)) {
            return R.fail("GRAPH 审批单需整批决策，请使用 /api/tool-approval/decide");
        }
        boolean ok = toolApprovalService.approve(id);
        return ok ? R.ok() : R.fail("审批失败：单不存在或已被决策");
    }

    /**
     * 拒绝。<b>仅限 SYNC 单</b>。
     * 防越权：仅当前租户 schema 内、由当前用户发起的单可被其拒绝。
     */
    @PostMapping("/{id}/deny")
    @PreAuthorize("isAuthenticated()")
    public R<Void> deny(@PathVariable Long id,
                        @RequestBody(required = false) String reason,
                        @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        Long tenantId = requireTenantId(headerTenantId);
        ToolApprovalRequest req = loadOwnedRequest(id, tenantId, "拒绝");
        if (req == null) {
            return R.fail("无权审批该请求：非当前租户/用户的审批单");
        }
        if (!isSyncMode(req)) {
            return R.fail("GRAPH 审批单需整批决策，请使用 /api/tool-approval/decide");
        }
        boolean ok = toolApprovalService.deny(
                id, reason == null || reason.isBlank() ? "人工拒绝" : reason);
        return ok ? R.ok() : R.fail("拒绝失败：单不存在或已被决策");
    }

    /**
     * GRAPH 通道整批决策：一次提交该 threadId 下全部 PENDING 单的决策。
     *
     * <p>返回的计数与 {@code resumeReady} 一律<b>回查 DB</b> 得到，不按「决策成功即置 true」推断：
     * 并发下可能有单被另一请求抢先决策，推断值会让前端发起非法续跑。
     */
    @PostMapping("/decide")
    @PreAuthorize("isAuthenticated()")
    public R<DecideResult> decide(
            @RequestBody @Validated DecideRequest request,
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        Long tenantId = requireTenantId(headerTenantId);
        List<ToolApprovalRequest> rows = loadOwnedThreadRows(request.threadId(), tenantId);
        List<ToolApprovalService.GraphDecision> decisions = buildGraphDecisions(rows, request);
        toolApprovalService.decideGraphBatch(tenantId, request.threadId(), decisions);
        // 决策后一律以 DB 为准回查，避免把「本次提交了几条」当成「现在是什么状态」
        return R.ok(toDecideResult(request.threadId(), reloadThreadRows(request.threadId(), tenantId)));
    }

    /**
     * 某一轮挂起的整批决策视图，供前端轮询决策进度与判断能否续跑。
     * threadId 走 query 参数，理由同 {@link #decide}。
     */
    @GetMapping("/decision")
    @PreAuthorize("isAuthenticated()")
    public R<ThreadDecision> decision(
            @RequestParam("threadId") String threadId,
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        Long tenantId = requireTenantId(headerTenantId);
        List<ToolApprovalRequest> rows = loadOwnedThreadRows(threadId, tenantId);
        return R.ok(toThreadDecision(threadId, rows));
    }

    /**
     * 校验 threadId 格式并读取该批次审批单，同时校验发起用户归属。
     *
     * <p>归属校验按「整批」而非逐单：同一 threadId 的单由同一轮挂起产生，任一单不属于当前用户
     * 即视为越权，直接拒绝整批操作，避免只校验首单被绕过。
     */
    private List<ToolApprovalRequest> loadOwnedThreadRows(String threadId, Long tenantId) {
        if (threadId.length() > THREAD_ID_MAX_LENGTH || !THREAD_ID_PATTERN.matcher(threadId).matches()) {
            throw new IllegalArgumentException("threadId 格式非法");
        }
        List<ToolApprovalRequest> rows = mapper.selectByThreadId(tenantId, threadId);
        if (rows == null || rows.isEmpty()) {
            throw new IllegalArgumentException("审批单不存在或无权访问");
        }
        Long currentUserId = UserContext.getCurrentUserId();
        for (ToolApprovalRequest row : rows) {
            if (!row.getRequesterUserId().equals(currentUserId)) {
                log.warn("[APPROVAL] 越权访问整批审批单：threadId={}, 期望用户={}, 实际用户={}",
                        threadId, currentUserId, row.getRequesterUserId());
                throw new IllegalArgumentException("审批单不存在或无权访问");
            }
        }
        return rows;
    }

    private List<ToolApprovalRequest> reloadThreadRows(String threadId, Long tenantId) {
        List<ToolApprovalRequest> rows = mapper.selectByThreadId(tenantId, threadId);
        return rows == null ? List.of() : rows;
    }

    /**
     * 把 API 决策项翻译成待更新的审批单，并强制「必须覆盖全部 PENDING 单」。
     *
     * <p>缺单会让框架 {@code validateFeedback} 拿不到某个 tool_call 的反馈而重新挂起，
     * 因此宁可 400 也不接受部分提交。
     */
    private List<ToolApprovalService.GraphDecision> buildGraphDecisions(
            List<ToolApprovalRequest> rows, DecideRequest request) {
        Map<String, ToolApprovalRequest> pendingByToolCallId = new LinkedHashMap<>();
        for (ToolApprovalRequest row : rows) {
            if (ToolApprovalStatus.PENDING.equals(row.getStatus())) {
                pendingByToolCallId.put(row.getToolCallId(), row);
            }
        }
        List<ToolApprovalService.GraphDecision> decisions = new ArrayList<>(request.decisions().size());
        Set<String> seen = new HashSet<>();
        for (DecideRequest.DecisionItem item : request.decisions()) {
            String toolCallId = item.toolCallId();
            if (!seen.add(toolCallId)) {
                throw new IllegalArgumentException("决策项重复：toolCallId=" + toolCallId);
            }
            ToolApprovalRequest target = pendingByToolCallId.get(toolCallId);
            if (target == null) {
                throw new IllegalArgumentException("决策项无效：toolCallId=" + toolCallId + " 无对应待审批单");
            }
            decisions.add(new ToolApprovalService.GraphDecision(
                    target.getId(), toApprovedFlag(item.decision(), toolCallId), item.reason()));
        }
        if (decisions.size() != pendingByToolCallId.size()) {
            throw new IllegalArgumentException("必须一次性决策该轮全部待审批单，缺 "
                    + (pendingByToolCallId.size() - decisions.size()) + " 条");
        }
        return decisions;
    }

    /**
     * API 决策词汇 → 是否批准。
     * 前端契约用 REJECTED，DB 词汇是 DENIED，故用布尔量做显式中转，避免两套词汇在此处混用。
     */
    private boolean toApprovedFlag(String decision, String toolCallId) {
        if (API_DECISION_APPROVED.equals(decision)) {
            return true;
        }
        if (API_DECISION_REJECTED.equals(decision)) {
            return false;
        }
        throw new IllegalArgumentException("decision 仅支持 APPROVED 或 REJECTED：toolCallId=" + toolCallId);
    }

    private DecideResult toDecideResult(String threadId, List<ToolApprovalRequest> rows) {
        Counts counts = Counts.of(rows);
        return new DecideResult(threadId, counts.total, counts.approved, counts.rejected,
                toolApprovalService.isResumeReady(threadId));
    }

    private ThreadDecision toThreadDecision(String threadId, List<ToolApprovalRequest> rows) {
        Counts counts = Counts.of(rows);
        // resumeState / resumeAttempts 必须取「最新一轮」：selectByThreadId 按 id 升序，整批首单是
        // 最早一轮，它的 attempts 是历史累计值，会让前端在新一轮刚挂起时就误判「续跑多次失败」而停轮询。
        List<ToolApprovalRequest> roundRows = ToolApprovalService.latestRoundRows(rows);
        ToolApprovalRequest first = roundRows.isEmpty() ? rows.get(0) : roundRows.get(0);
        return new ThreadDecision(threadId, first.getApprovalMode(), counts.total, counts.pending,
                counts.approved, counts.rejected, counts.executed,
                first.getResumeState(), first.getResumeAttempts() == null ? 0 : first.getResumeAttempts(),
                toolApprovalService.isResumeReady(threadId),
                // 上限一并下发：前端据此判「续跑已耗尽」，避免与后端可配值双轨分叉
                toolApprovalService.maxResumeAttempts());
    }

    /** 一批审批单的状态计数；executed 仅用于展示，不参与 resumeReady 判定。 */
    private record Counts(int total, int pending, int approved, int rejected, int executed) {

        static Counts of(List<ToolApprovalRequest> rows) {
            int pending = 0;
            int approved = 0;
            int rejected = 0;
            int executed = 0;
            for (ToolApprovalRequest row : rows) {
                String status = row.getStatus();
                if (ToolApprovalStatus.PENDING.equals(status)) {
                    pending++;
                } else if (ToolApprovalStatus.DENIED.equals(status)) {
                    rejected++;
                } else if (ToolApprovalStatus.EXECUTED.equals(status)) {
                    // EXECUTED 既是「已批准」也是「已执行完」，两个计数都要计入
                    approved++;
                    executed++;
                } else if (ToolApprovalStatus.APPROVED.equals(status)) {
                    approved++;
                }
            }
            return new Counts(rows.size(), pending, approved, rejected, executed);
        }
    }

    /** 校验租户头（铁律：租户 ID 仅取请求头）。 */
    private Long requireTenantId(Long headerTenantId) {
        if (headerTenantId == null) {
            throw new IllegalArgumentException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
        return headerTenantId;
    }

    /** 校验并归一化可选的 mode 过滤参数；空值表示不过滤。 */
    private String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return null;
        }
        String normalized = mode.trim().toUpperCase();
        if (!ToolApprovalService.MODE_SYNC.equals(normalized)
                && !ToolApprovalService.MODE_GRAPH.equals(normalized)) {
            throw new IllegalArgumentException("mode 仅支持 SYNC 或 GRAPH");
        }
        return normalized;
    }

    /**
     * 读取审批单并校验归属（租户 + 发起用户）。
     * 越权与不存在合并为同一结果，避免通过返回差异探测单 id 是否存在。
     */
    private ToolApprovalRequest loadOwnedRequest(Long id, Long tenantId, String action) {
        ToolApprovalRequest req = mapper.selectById(id);
        if (req == null || !req.getTenantId().equals(tenantId)
                || !req.getRequesterUserId().equals(UserContext.getCurrentUserId())) {
            log.warn("[APPROVAL] 越权/无效{}请求：id={}, 期望租户={}, 实际租户={}, 期望用户={}, 实际用户={}",
                    action, id, tenantId, req == null ? null : req.getTenantId(),
                    UserContext.getCurrentUserId(), req == null ? null : req.getRequesterUserId());
            return null;
        }
        return req;
    }

    private boolean isSyncMode(ToolApprovalRequest req) {
        return ToolApprovalService.MODE_SYNC.equals(req.getApprovalMode());
    }
}
