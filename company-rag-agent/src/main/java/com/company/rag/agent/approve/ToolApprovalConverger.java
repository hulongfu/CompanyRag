package com.company.rag.agent.approve;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 审批超时收敛器：后台周期扫描各租户 schema 中超时的 PENDING 审批单，自动转 DENIED。
 * <p>
 * 项目未开启 @EnableScheduling，故仿 {@code AuditLogAsyncWriter} 自建单线程调度器。
 * 兜底目标：即使同步等待线程在超时后已转 DENIED，这里保证「会话外残留 PENDING」不成为孤儿。
 * <p>
 * 关键实现约束（已核实拦截器源码）：本器线程无租户上下文（scheduler 线程 schema=public），
 * 而 {@code TenantSchemaInterceptor}（TenantSchemaInterceptor L90）要求 schema 与 tenantId
 * 双非空才进入租户分支（SET search_path），{@code TenantLineHandler} 又取 tenantId 追加条件。
 * 因此必须【同时 setSchema + setTenantId】，只 setSchema 会落 public + tenant_id=null 致查不到。
 * 遍历时用 {@code public.sys_tenant}（ignoreTable 豁免，反查可靠）取 schemaName→tenantId。
 *
 * <p><b>多实例互斥（spec §6.6-2）</b>：每个租户的收敛前先取 Redisson 锁
 * {@code rag:lock:approval:converge:{tenantId}}，{@code tryLock(0, 30s)} —— waitTime=0
 * 表示拿不到立即跳过本轮（其他实例正在收敛），leaseTime=30s 不启看门狗（异常持有不会留下永久锁）。
 * 单条更新走 {@link ToolApprovalRequestMapper#convergeTimeout} 的条件更新
 * （{@code WHERE status='PENDING'}），即使锁因 Redis 失效而失守，也不会把已决策的终态覆盖回 DENIED。
 *
 * <p><b>超时不跑续跑流（spec §6.6-1）</b>：本器是 30s 单线程调度器，在其中同步跑 {@code graph.stream}
 * 会阻塞调度线程、拖垮所有租户的收敛。GRAPH 单超时只置 {@code DENIED + resume_state='NONE'}，
 * 由前端 {@code decision} 轮询拿到 {@code resumeReady=true} 后自行发起续跑（注入 REJECTED 让 graph
 * 走完并释放线程）；用户长时间不回来由 {@code CheckpointReclaimJob} 兜底回收 checkpoint。
 */
@Slf4j
@Component
public class ToolApprovalConverger {

    /** 收敛任务的多实例互斥锁前缀（按租户加锁，不同租户互不阻塞）。 */
    static final String CONVERGE_LOCK_PREFIX = "rag:lock:approval:converge:";

    /** 锁租约（秒）。任务实际耗时须远小于此值，超时即视为异常实例并已放弃本轮。 */
    private static final long LOCK_LEASE_SECONDS = 30L;

    private final ToolApprovalRequestMapper mapper;
    private final ApprovalProperties props;
    private final TenantMapper tenantMapper;
    private final JdbcTemplate jdbcTemplate;
    private final RedissonClient redissonClient;
    private final ToolApprovalMetrics metrics;

    private ScheduledExecutorService scheduler;

    public ToolApprovalConverger(ToolApprovalRequestMapper mapper,
                                 ApprovalProperties props,
                                 TenantMapper tenantMapper,
                                 JdbcTemplate jdbcTemplate,
                                 RedissonClient redissonClient,
                                 ToolApprovalMetrics metrics) {
        this.mapper = mapper;
        this.props = props;
        this.tenantMapper = tenantMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.redissonClient = redissonClient;
        this.metrics = metrics;
    }

    @PostConstruct
    public void start() {
        if (!props.isEnabled()) {
            return; // 总开关关闭不启动
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tool-approval-converger");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::converge, 30, 30, TimeUnit.SECONDS);
        log.info("[APPROVAL] 超时收敛器启动：超时阈值 {}s", props.getTimeoutSeconds());
    }

    /**
     * readiness 转绿后立即补跑一轮收敛，闭合「启动 30s 积压盲区」（计划文档 §34 警告 1 / runbook 6.2 第 15 条）。
     *
     * <p>原缺陷：积压 Gauge 在 {@link ToolApprovalMetrics} 构造期注册、初值 0.0，而 {@link #start()} 的
     * {@code scheduleWithFixedDelay} 首轮延迟 30s。实例在 readiness 转绿（实测约 21s）后的 30s 窗口内
     * 上报 0.0，DB 真值可能很高；整批同时重启时 {@code max()} 同样为 0，
     * {@code CompanyRagApprovalBacklogHigh} 在该窗口内完全静默（且会把已经累计中的 {@code for: 5m} 打回）。
     *
     * <p><b>为什么挂 {@link ApplicationReadyEvent} 而不是把 initialDelay 改成 0</b>：
     * {@code tool_approval_request} 的建表/加列迁移 {@code migrateToolApprovalTable} 是
     * {@code ApplicationRunner}，在容器 refresh 之后才执行；{@code @PostConstruct} 期全新库上该表
     * 可能还不存在，首轮会查不到表并把积压误置 0。Ready 事件在全部 Runner 跑完之后发布，
     * 此时表结构必然就绪。
     *
     * <p><b>为什么用 {@code execute} 提交而不是直接调用</b>：Ready 事件的监听器同步跑在主启动线程上，
     * 直接调用会让一轮 DB 扫描阻塞启动收尾；提交给同一个单线程调度器既异步执行，又与 30s 周期任务
     * 天然串行（同实例内不会并发收敛）。跨实例仍由 {@code convergeWithLock} 的租户锁互斥。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void convergeOnceOnReady() {
        if (scheduler == null) {
            return; // 总开关关闭时未建调度器，与 start() 同口径
        }
        scheduler.execute(this::converge);
    }

    /**
     * 遍历所有租户 schema，把超时的 PENDING 单置为 DENIED，并刷新积压 Gauge。
     * 每个 schema：先经 public.sys_tenant 反查 tenantId（在未 set 上下文时查询，命中 public），
     * 再 setSchema + setTenantId 双上下文使 Mapper 命中正确租户 schema，finally clear。
     * <p>单个租户异常只跳过该租户，不影响其余租户（否则一个坏 schema 会让全部租户的审批永不收敛）。
     *
     * <p><b>积压值的可信性语义（§46，闭合 §37 警告 2）</b>：积压是「各租户求和」，只要有一个租户
     * 没统计上，本轮算出的就是**必然偏低**的局部总数。旧实现在这种情况下仍照发该局部总数，
     * DB / sys_tenant 抖动时会把真积压压成 0（甚至精确写 0），
     * {@code max(agent_approval_pending) > 10} 于是把「测不到」读成「无积压」，
     * 还会打断 {@code CompanyRagApprovalBacklogHigh} 已累计中的 {@code for: 5m}。现在：
     * <ul>
     *   <li>只有**全部** schema 都统计成功才发布积压值；否则保留上一次可信值，
     *       并记一次 {@code agent_approval_converge_failures_total}，由
     *       {@code CompanyRagApprovalBacklogUnknown} 把「测不到」变成有声告警；</li>
     *   <li>「收敛动作失败」与「统计失败」分开兜底：收敛（拿锁 / 条件更新）失败**不**影响统计，
     *       未收敛的超时单仍是 PENDING，统计值只偏高不偏低，属安全方向；</li>
     *   <li>反查不到租户（无记录或反查异常）同样按不可信处理：该 schema 的 PENDING 完全不在求和里。</li>
     * </ul>
     * 保留上次值的代价是 DB 长时间不可用时面板会显示陈旧数字，因此该计数器必须与积压看板同屏看。
     */
    void converge() {
        List<String> schemaNames;
        try {
            schemaNames = jdbcTemplate.queryForList(
                    "SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%'",
                    String.class);
        } catch (Exception e) {
            log.warn("[APPROVAL] 枚举租户 schema 失败（跳过本次收敛）：{}", e.getMessage());
            metrics.recordConvergeFailure();
            return;
        }

        long pendingBacklog = 0L;
        boolean backlogComplete = true;
        for (String schema : schemaNames) {
            Long tenantId = lookupTenantId(schema);
            if (tenantId == null) {
                backlogComplete = false;
                metrics.recordConvergeFailure();
                continue;
            }
            try {
                convergeWithLock(schema, tenantId);
            } catch (Exception e) {
                log.warn("[APPROVAL] schema {} 收敛异常（跳过，不影响下次）：{}", schema, e.getMessage());
                TenantContext.clear(); // 确保上下文清理
            }
            // 积压统计独立于收敛动作：只读计数，无需互斥，也不该因为别的实例持锁 / 收敛报错就漏统计该租户
            try {
                pendingBacklog += countPending(schema, tenantId);
            } catch (Exception e) {
                log.warn("[APPROVAL] schema {} 积压统计失败（本轮积压不可信）：{}", schema, e.getMessage());
                backlogComplete = false;
                metrics.recordConvergeFailure();
            }
        }
        if (backlogComplete) {
            metrics.setPendingBacklog(pendingBacklog);
        } else {
            log.warn("[APPROVAL] 本轮存在统计失败的租户，保留上一次积压值、不发布局部总数（本轮仅统计到 {}）",
                    pendingBacklog);
        }
    }

    /**
     * 由 schema 名反查 tenantId。
     *
     * @return 反查到的租户 ID；{@code null} 表示该 schema 的租户无法确定（无对应记录或反查异常），
     *         调用方须按「该 schema 的积压不可知」处理，不能当成 0
     */
    private Long lookupTenantId(String schema) {
        try {
            // 反查必须在未 set 上下文（public）时进行：sys_tenant 被 ignoreTable 豁免，不加 tenant 条件
            Tenant tenant = tenantMapper.selectOne(
                    new LambdaQueryWrapper<Tenant>().eq(Tenant::getSchemaName, schema));
            if (tenant == null || tenant.getId() == null) {
                log.warn("[APPROVAL] schema {} 在 sys_tenant 无对应租户，跳过", schema);
                return null;
            }
            return tenant.getId();
        } catch (Exception e) {
            log.warn("[APPROVAL] schema {} 反查租户失败（跳过，不影响下次）：{}", schema, e.getMessage());
            TenantContext.clear();
            return null;
        }
    }

    /**
     * 统计单个租户当前待决策（PENDING）审批单数，用于积压 Gauge。
     *
     * <p>放在收敛之后统计，读到的是「本轮收敛完还剩多少没人决策」，告警语义才是真积压。
     */
    private long countPending(String schema, Long tenantId) {
        TenantContext.setSchema(schema);
        TenantContext.setTenantId(tenantId);
        try {
            Long count = mapper.selectCount(new LambdaQueryWrapper<ToolApprovalRequest>()
                    .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING));
            return count == null ? 0L : count;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 取到租户级分布式锁后收敛；拿不到锁说明其他实例正在收敛，直接跳过本轮。
     * 锁在 {@code finally} 中按 {@code isHeldByCurrentThread()} 判定后释放，避免误释放他人锁。
     */
    private void convergeWithLock(String schema, Long tenantId) throws InterruptedException {
        RLock lock = redissonClient.getLock(CONVERGE_LOCK_PREFIX + tenantId);
        boolean locked = lock.tryLock(0L, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
        if (!locked) {
            log.debug("[APPROVAL] 收敛锁被其他实例持有，跳过本轮 tenantId={}", tenantId);
            return;
        }
        try {
            convergeTenant(schema, tenantId);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 收敛单个租户：超时 PENDING → DENIED（GRAPH 单同时把 resume_state 复位为 NONE 以放行续跑）。
     *
     * <p>租户上下文双设（schema + tenantId），try-finally clear。
     *
     * @return 实际收敛（影响行数 &gt; 0）的审批单数量
     */
    int convergeTenant(String schema, Long tenantId) {
        // 双上下文（拦截器要求 schema+tenantId 双非空才走租户分支），try-finally clear
        TenantContext.setSchema(schema);
        TenantContext.setTenantId(tenantId);
        try {
            LocalDateTime threshold = LocalDateTime.now().minusSeconds(props.getTimeoutSeconds());
            List<ToolApprovalRequest> expired = mapper.selectList(
                    new LambdaQueryWrapper<ToolApprovalRequest>()
                            .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING)
                            .lt(ToolApprovalRequest::getRequestedAt, threshold));
            LocalDateTime now = LocalDateTime.now();
            int converged = 0;
            for (ToolApprovalRequest row : expired) {
                // 条件更新：影响 0 行 = 该单在本轮扫描后被人工决策，绝不能覆盖其终态
                String mode = row.getApprovalMode() == null
                        ? ToolApprovalService.MODE_SYNC : row.getApprovalMode();
                int rows = mapper.convergeTimeout(row.getId(), tenantId,
                        timeoutMessage(props.getTimeoutSeconds()), now, mode);
                if (rows > 0) {
                    converged++;
                    metrics.recordDecision(mode, ToolApprovalMetrics.DECISION_TIMEOUT);
                    // 超时同样终结了等待：等待时长以超时时刻为准，供超时率与等待时长一起看
                    metrics.recordWait(mode, row.getRequestedAt(), now);
                    log.info("[APPROVAL] 超时转 DENIED id={}, tool={}, mode={}, tenantId={}",
                            row.getId(), row.getToolName(), mode, tenantId);
                }
            }
            return converged;
        } finally {
            TenantContext.clear();
        }
    }

    /** 超时拒绝文案（与 {@code ToolApprovalService.await} 的超时文案同口径）。 */
    private static String timeoutMessage(long timeoutSeconds) {
        return "审批超时(" + timeoutSeconds + "s)，已自动拒绝";
    }

    @PreDestroy
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
