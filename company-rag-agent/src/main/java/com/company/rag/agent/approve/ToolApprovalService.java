package com.company.rag.agent.approve;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.common.security.SensitiveDataRedactor;
import com.company.rag.tenant.context.TenantContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 人类审批门服务（方案 A 同步等待）。
 * <p>
 * 设计：审批门是叠加的"人肉确认业务恰当性"层，不削弱/替代各工具既有硬校验（如
 * {@code ExecuteTool} 的命令白名单、{@code DatabaseQueryTool} 的只读 SQL 校验）。
 * 判定 = 工具 self-declared {@link AgentTool#requiresApproval()} OR 高危兜底集
 * （防个别工具漏声明导致默认放行）。
 * <p>
 * 出租户上下文处理约定：本服务不 set/clear TenantContext，沿用调用线程的上下文。
 * 方案 A 的落库/轮询/approve 后 execute 都在 agent 异步子线程内完成 —— 该线程已由
 * {@code caller} 手动 setSchema + setTenantId，命中正确租户 schema。
 * <p>
 * 幂等/并发：approve/deny 采用【原子条件更新】（WHERE id=? AND status=PENDING）并依据
 * 影响行数判定成败。PENDING 是唯一可决策状态，同时只有一个操作能成功，杜绝并发覆盖与
 * 重复决策（read-modify-write 竞态）。
 */
@Slf4j
@Service
public class ToolApprovalService {

    /** 审批超时（含收敛器）统一拒绝文案，避免多处漂移 */
    private static final String TIMEOUT_DENY_MSG = "审批超时";

    private final ToolApprovalRequestMapper mapper;
    private final ApprovalProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 待审批等待者：requestId → 唤醒闸门。approve/deny 决策成功后 countDown，
     * 让同实例的 await 立刻重查 DB，取代固定间隔轮询（跨实例仍由兜底轮询覆盖）。
     * <p>
     * 生命周期不变式：latch 由 {@link #createRequest} 创建、<b>仅由 {@link #await} 的 finally 移除</b>。
     * 因此调用方必须 createRequest → await 配对；只 createRequest 不 await 会让该 id 的 latch 永不移除。
     */
    private final ConcurrentHashMap<Long, CountDownLatch> waiters = new ConcurrentHashMap<>();

    public ToolApprovalService(ToolApprovalRequestMapper mapper, ApprovalProperties props) {
        this.mapper = mapper;
        this.props = props;
    }

    /**
     * 创建审批单（PENDING 落库）。租户上下文取自调用线程，不新起上下文（铁律）。
     */
    public ToolApprovalRequest createRequest(String toolName, Map<String, Object> params) {
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setTenantId(TenantContext.getTenantId());
        req.setToolName(toolName);
        req.setArgsJson(toJson(params));
        req.setSessionId(TenantContext.getSessionId());
        req.setRequesterUserId(TenantContext.getUserId());
        req.setStatus(ToolApprovalStatus.PENDING);
        req.setRequestedAt(LocalDateTime.now());
        mapper.insert(req);
        // 注册唤醒闸门：必须在 insert 拿到自增 id 之后、返回给调用方之前完成，
        // 保证调用方紧接着进入 await 时 latch 一定可见（同实例 approve 才能即时唤醒）。
        waiters.put(req.getId(), new CountDownLatch(1));
        log.info("[APPROVAL] 待审批单创建 id={}, tool={}, tenantId={}", req.getId(), toolName, TenantContext.getTenantId());
        return req;
    }

    /**
     * 是否命中审批：总开关关闭一律 false；否则 高危兜底集 或 tool.requiresApproval()。
     */
    public boolean needsApproval(String toolName, AgentTool tool) {
        if (tool == null) {
            return false;
        }
        if (!props.isEnabled()) {
            return false;
        }
        return highRiskTools().contains(toolName) || tool.requiresApproval();
    }

    /**
     * 同步等待人工结果：仍在调用线程内阻塞，同实例靠 latch 唤醒、跨实例靠兜底轮询收敛。
     * 返回是否放行执行。超时在等待线程内直接收敛为 DENIED（与会话外收敛器双保险）。
     * <p><b>注意：本方法未异步化</b>，阻塞的是 Agent 线程（有效并发 4）。latch 只降低 DB 负载
     * 与唤醒延迟，不改变"待审批会占住线程"这一事实，因此不构成开启审批开关的条件。
     */
    public ApprovalVerdict await(Long requestId, String toolName) {
        long deadline = System.currentTimeMillis() + props.getTimeoutSeconds() * 1000L;
        try {
            while (System.currentTimeMillis() < deadline) {
                ToolApprovalRequest row = mapper.selectById(requestId);
                if (row == null) {
                    log.warn("[APPROVAL] 审批单不存在 id={}", requestId);
                    return ApprovalVerdict.deny("审批单不存在");
                }
                if (ToolApprovalStatus.EXECUTED.equals(row.getStatus())) {
                    return ApprovalVerdict.proceed();
                }
                if (ToolApprovalStatus.DENIED.equals(row.getStatus())) {
                    return ApprovalVerdict.deny(row.getResult());
                }
                // 同实例：等 approve/deny 的 countDown，近零延迟；跨实例本实例无 latch，
                // 退回带间隔的兜底轮询（间隔已放宽到 2s，仅为覆盖多实例部署）。
                CountDownLatch latch = waiters.get(requestId);
                if (latch != null) {
                    // 必须带超时：否则误唤醒或始终无人决策时会永久挂死，绕过 timeoutSeconds
                    latch.await(props.getPollIntervalMs(), TimeUnit.MILLISECONDS);
                } else {
                    Thread.sleep(props.getPollIntervalMs());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApprovalVerdict.deny("等待被中断");
        } finally {
            // latch 的移除由本方法独家负责（approve/deny 只 countDown 不 remove），
            // try 必须包住整个循环，否则提前 return 与超时路径都会留下永久残留条目。
            waiters.remove(requestId);
        }
        // 超时：直接收敛为 DENIED（此时本线程的 latch 已移除，deny 内 countDown 判空跳过，
        // 等待方正是本线程且已放弃，无需唤醒）
        String msg = timeoutMessage(props.getTimeoutSeconds());
        deny(requestId, msg);
        return ApprovalVerdict.deny(msg);
    }

    /**
     * 批准：基于状态机的原子条件更新。仅 PENDING 单能成功，天然幂等且防并发覆盖。
     *
     * @return true 表示本次调用成功把它从 PENDING 更新为 EXECUTED
     */
    public boolean approve(Long id) {
        LambdaUpdateWrapper<ToolApprovalRequest> wrapper = new LambdaUpdateWrapper<ToolApprovalRequest>()
                .eq(ToolApprovalRequest::getId, id)
                .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING);
        ToolApprovalRequest update = new ToolApprovalRequest();
        update.setStatus(ToolApprovalStatus.EXECUTED);
        update.setDecidedAt(LocalDateTime.now());
        int rows = mapper.update(update, wrapper);
        if (rows > 0) {
            wakeUpWaiter(id);
            log.info("[APPROVAL] 已批准 id={}", id);
            return true;
        }
        log.warn("[APPROVAL] 单不存在或已被决策，忽略重复 approve id={}", id);
        return false;
    }

    /**
     * 拒绝：基于状态机的原子条件更新。仅 PENDING 单能成功，天然幂等且防并发覆盖。
     *
     * @return true 表示本次调用成功把它从 PENDING 更新为 DENIED
     */
    public boolean deny(Long id, String reason) {
        LambdaUpdateWrapper<ToolApprovalRequest> wrapper = new LambdaUpdateWrapper<ToolApprovalRequest>()
                .eq(ToolApprovalRequest::getId, id)
                .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING);
        ToolApprovalRequest update = new ToolApprovalRequest();
        update.setStatus(ToolApprovalStatus.DENIED);
        update.setResult(reason);
        update.setDecidedAt(LocalDateTime.now());
        int rows = mapper.update(update, wrapper);
        if (rows > 0) {
            wakeUpWaiter(id);
            log.info("[APPROVAL] 已拒绝 id={}, reason={}", id, reason);
            return true;
        }
        return false;
    }

    /**
     * 唤醒同实例的等待线程。
     * <p>必须判空：审批请求可能打到另一个实例（该实例的 waiters 里没有这个 id），
     * 直接 get().countDown() 会 NPE —— DB 已置为终态但审批接口返回 500。
     * <p>只 countDown 不 remove：移除由 await 的 finally 独家负责。若在此抢先 remove，
     * 尚未进入 latch.await 的等待线程会退回 sleep 兜底，白丢同实例即时唤醒。重复 countDown 幂等。
     */
    private void wakeUpWaiter(Long id) {
        CountDownLatch latch = waiters.get(id);
        if (latch != null) {
            latch.countDown();
        }
    }

    public long getTimeoutSeconds() {
        return props.getTimeoutSeconds();
    }

    private Set<String> highRiskTools() {
        if (props.getHighRiskTools() == null || props.getHighRiskTools().isBlank()) {
            return Set.of();
        }
        return Arrays.stream(props.getHighRiskTools().split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    /**
     * 审批单入参序列化。出口统一脱敏：入参可能携带密钥，而 args_json 会落库并被审批中心页面渲染。
     * 脱敏只遮盖值、保留键名与结构，否则审批人无法判断该不该放行。
     */
    private String toJson(Map<String, Object> params) {
        try {
            return SensitiveDataRedactor.redact(objectMapper.writeValueAsString(params));
        } catch (JsonProcessingException e) {
            log.warn("参数序列化失败，存原始 toString", e);
            return SensitiveDataRedactor.redact(String.valueOf(params));
        }
    }

    /** 统一超时拒绝文案（附具体阈值秒数） */
    private String timeoutMessage(long seconds) {
        return TIMEOUT_DENY_MSG + "(" + seconds + "s)，已自动拒绝";
    }

    /** 审批等待裁决。 */
    public static final class ApprovalVerdict {
        private final boolean proceed;
        private final String denyMessage;

        private ApprovalVerdict(boolean proceed, String denyMessage) {
            this.proceed = proceed;
            this.denyMessage = denyMessage;
        }

        public static ApprovalVerdict proceed() {
            return new ApprovalVerdict(true, null);
        }

        public static ApprovalVerdict deny(String msg) {
            return new ApprovalVerdict(false, msg);
        }

        public boolean shouldProceed() {
            return proceed;
        }

        public String getDenyMessage() {
            return denyMessage;
        }
    }
}
