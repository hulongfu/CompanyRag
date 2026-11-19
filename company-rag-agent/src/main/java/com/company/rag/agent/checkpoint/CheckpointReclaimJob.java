package com.company.rag.agent.checkpoint;

import com.company.rag.agent.approve.ToolApprovalRequestMapper;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Agent checkpoint 回收任务：清理孤儿 checkpoint，并回收卡在 {@code RUNNING} 的僵尸续跑单。
 *
 * <p><b>为什么需要它</b>：图挂起（GRAPH 审批）会把状态写进 {@code GraphThread}/{@code GraphCheckpoint}，
 * 但审批超时收敛器只改审批单、不释放 checkpoint；用户关掉页面或续跑失败后不再回来，就会留下
 * 永不释放的孤儿 checkpoint（spec §6.6-3，决策 D2 选 (b)）。同时续跑进程崩溃会把
 * {@code resume_state} 永久停在 {@code RUNNING}，使 {@code resumeReady} 恒 false、该轮审批永久悬挂
 * （spec §6.6-4），故本任务一并承担僵尸回收。
 *
 * <p><b>必须逐租户 schema 执行</b>：{@code GraphThread}/{@code GraphCheckpoint} 均无 {@code tenant_id} 列
 * （隔离完全依赖 schema），{@code is_released} 只在 {@code GraphThread} 上，跨 schema 一条 SQL 搞不定。
 * 且清理语句<b>必须带 schema 限定</b>：裸表名会打到 {@code search_path} 首位的 schema，跨租户误删。
 *
 * <p><b>多实例互斥</b>：每租户取 Redisson 锁 {@code rag:lock:checkpoint:reclaim:{tenantId}}，
 * {@code tryLock(0, 30s)}（waitTime=0 拿不到即跳过本轮；leaseTime=30s 不启看门狗）。
 *
 * <p><b>不调用 {@code saver.release()}</b>：框架 {@code release()} 的语义未经实证（业务代码 0 调用），
 * 故释放动作直接改表。
 */
@Slf4j
@Component
public class CheckpointReclaimJob {

    /** 回收/僵尸任务的多实例互斥锁前缀（与收敛器分键，两类任务不互相阻塞）。 */
    static final String RECLAIM_LOCK_PREFIX = "rag:lock:checkpoint:reclaim:";

    /** 锁租约（秒），须远大于单租户任务耗时。 */
    private static final long LOCK_LEASE_SECONDS = 30L;

    /**
     * 租户 schema 名的结构白名单：schema 名要拼进 SQL 标识符位置（无法参数绑定），
     * 虽然取值来自 {@code information_schema} 与 {@code public.sys_tenant}，仍必须校验，
     * 避免脏数据把任意标识符拼进 DML。{@code tenant_} 前缀由 {@code TenantServiceImpl} 统一生成。
     */
    private static final java.util.regex.Pattern SCHEMA_NAME_PATTERN =
            java.util.regex.Pattern.compile("^tenant_[a-z0-9_]{1,58}$");

    /** agent 挂起线程的 thread_name 前缀（业务键 {@code ag:{tenantId}:{UUID}}）。 */
    private static final String AGENT_THREAD_NAME_PREFIX = "ag:";

    private final ToolApprovalRequestMapper approvalMapper;
    private final ApprovalProperties props;
    private final TenantMapper tenantMapper;
    private final JdbcTemplate jdbcTemplate;
    private final RedissonClient redissonClient;

    private ScheduledExecutorService scheduler;

    public CheckpointReclaimJob(ToolApprovalRequestMapper approvalMapper,
                                ApprovalProperties props,
                                TenantMapper tenantMapper,
                                JdbcTemplate jdbcTemplate,
                                RedissonClient redissonClient) {
        this.approvalMapper = approvalMapper;
        this.props = props;
        this.tenantMapper = tenantMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.redissonClient = redissonClient;
    }

    @PostConstruct
    public void start() {
        if (!props.isEnabled()) {
            return; // 审批总开关关闭时不存在 GRAPH 挂起，无需回收
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "checkpoint-reclaim-job");
            t.setDaemon(true);
            return t;
        });
        // 回收属于兜底清理，频率放宽到 5 分钟，避免持续扫 information_schema 与各租户表
        scheduler.scheduleWithFixedDelay(this::reclaimAll, 60, 300, TimeUnit.SECONDS);
        log.info("[APPROVAL] checkpoint 回收任务启动：保留 {} 天，僵尸续跑阈值 {} 分钟",
                props.getCheckpointRetentionDays(), props.getResumeZombieMinutes());
    }

    /** 遍历全部租户 schema 逐个回收；单租户异常不影响其余租户。 */
    void reclaimAll() {
        List<String> schemaNames;
        try {
            schemaNames = jdbcTemplate.queryForList(
                    "SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%'",
                    String.class);
        } catch (Exception e) {
            log.warn("[APPROVAL] 枚举租户 schema 失败（跳过本次回收）：{}", e.getMessage());
            return;
        }

        for (String schema : schemaNames) {
            try {
                // 反查必须在未 set 上下文（public）时进行：sys_tenant 被 ignoreTable 豁免
                Tenant tenant = tenantMapper.selectOne(
                        new LambdaQueryWrapper<Tenant>().eq(Tenant::getSchemaName, schema));
                if (tenant == null || tenant.getId() == null) {
                    log.warn("[APPROVAL] schema {} 在 sys_tenant 无对应租户，跳过回收", schema);
                    continue;
                }
                reclaimWithLock(schema, tenant.getId());
            } catch (Exception e) {
                log.warn("[APPROVAL] schema {} 回收异常（跳过，不影响下次）：{}", schema, e.getMessage());
                TenantContext.clear();
            }
        }
    }

    /** 取到租户级分布式锁后回收；拿不到说明其他实例在做，跳过本轮。 */
    private void reclaimWithLock(String schema, Long tenantId) throws InterruptedException {
        RLock lock = redissonClient.getLock(RECLAIM_LOCK_PREFIX + tenantId);
        boolean locked = lock.tryLock(0L, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
        if (!locked) {
            log.debug("[APPROVAL] 回收锁被其他实例持有，跳过本轮 tenantId={}", tenantId);
            return;
        }
        try {
            reclaimTenant(schema, tenantId);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 回收单个租户：先收僵尸续跑单，再清孤儿 checkpoint。
     *
     * <p>顺序不可颠倒——僵尸单被打回 {@code FAILED} 后仍可能有正常续跑意图，其 checkpoint 由保留期
     * 兜底；若先删 checkpoint，僵尸单即使恢复 {@code resumeReady} 也无 checkpoint 可续。
     *
     * @return 本租户被标记释放的孤儿 thread 数量
     */
    int reclaimTenant(String schema, Long tenantId) {
        if (schema == null || !SCHEMA_NAME_PATTERN.matcher(schema).matches()) {
            log.warn("[APPROVAL] schema 名不符合白名单，跳过回收：{}", schema);
            return 0;
        }
        reclaimZombieResume(tenantId, schema);
        return reclaimOrphanCheckpoints(schema, tenantId);
    }

    /**
     * 僵尸 {@code RUNNING} 回收：按 {@code resume_started_at} 超阈值置 {@code FAILED}。
     *
     * <p>走 Mapper（不带 schema 前缀）故需双设租户上下文；{@code resume_attempts} 不递增，
     * 重试上限由抢占 SQL 把守。
     */
    void reclaimZombieResume(Long tenantId, String schema) {
        TenantContext.setSchema(schema);
        TenantContext.setTenantId(tenantId);
        try {
            OffsetDateTime threshold = OffsetDateTime.now().minusMinutes(props.getResumeZombieMinutes());
            int rows = approvalMapper.reclaimZombieResume(tenantId, threshold);
            if (rows > 0) {
                log.info("[APPROVAL] 僵尸续跑回收 tenantId={} schema={} 置 FAILED 行数={}",
                        tenantId, schema, rows);
            }
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 清理孤儿 checkpoint：取 {@code thread_name LIKE 'ag:%'}、未释放且最后一个 checkpoint 早于保留期的
     * thread，删除其 checkpoint 并把 thread 标记为已释放。
     *
     * <p>SELECT/DELETE/UPDATE 三处表名<b>全部带 schema 限定</b>（裸表名会随 search_path 漂移）。
     * uuid 数组用 {@code ConnectionCallback + createArrayOf} 绑定（仓内已有 3 处先例），
     * 直接给 {@code JdbcTemplate} 传 {@code UUID[]} 会被 PG 驱动按对象序列化而类型不匹配。
     *
     * @return 被标记释放的 thread 数量
     */
    int reclaimOrphanCheckpoints(String schema, Long tenantId) {
        int retentionDays = props.getCheckpointRetentionDays();
        // make_interval 让保留期走参数绑定，不拼进 interval 字面量
        String selectSql = """
                SELECT t.thread_id
                  FROM %1$s.GraphThread t
                  JOIN %1$s.GraphCheckpoint c ON c.thread_id = t.thread_id
                 WHERE t.is_released = FALSE
                   AND t.thread_name LIKE ?
                 GROUP BY t.thread_id
                HAVING MAX(c.saved_at) < now() - make_interval(days => ?)
                """.formatted(schema);

        List<UUID> orphanThreadIds = new ArrayList<>();
        try {
            List<String> raw = jdbcTemplate.query(selectSql,
                    (ResultSet rs) -> {
                        List<String> ids = new ArrayList<>();
                        while (rs.next()) {
                            ids.add(rs.getString(1));
                        }
                        return ids;
                    },
                    AGENT_THREAD_NAME_PREFIX + "%", retentionDays);
            for (String id : raw) {
                try {
                    orphanThreadIds.add(UUID.fromString(id));
                } catch (IllegalArgumentException e) {
                    // 框架列类型异常属数据问题，跳过该条而不是中断整租户回收
                    log.warn("[APPROVAL] thread_id 非 UUID，跳过 schema={} value={}", schema, id);
                }
            }
        } catch (Exception e) {
            log.warn("[APPROVAL] 孤儿 checkpoint 查询失败，跳过本租户 schema={} tenantId={}：{}",
                    schema, tenantId, e.getMessage());
            return 0;
        }

        if (orphanThreadIds.isEmpty()) {
            return 0;
        }

        UUID[] threadIds = orphanThreadIds.toArray(new UUID[0]);
        Integer deleted = jdbcTemplate.execute((ConnectionCallback<Integer>) conn -> {
            Array uuidArray = conn.createArrayOf("uuid", threadIds);
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + schema + ".GraphCheckpoint WHERE thread_id = ANY(?)")) {
                ps.setArray(1, uuidArray);
                return ps.executeUpdate();
            } finally {
                uuidArray.free();
            }
        });

        Integer released = jdbcTemplate.execute((ConnectionCallback<Integer>) conn -> {
            Array uuidArray = conn.createArrayOf("uuid", threadIds);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + schema + ".GraphThread SET is_released = TRUE WHERE thread_id = ANY(?)")) {
                ps.setArray(1, uuidArray);
                return ps.executeUpdate();
            } finally {
                uuidArray.free();
            }
        });

        log.info("[APPROVAL] 孤儿 checkpoint 回收 schema={} tenantId={} threads={} 删除 checkpoint={} 标记释放={}",
                schema, tenantId, threadIds.length, deleted, released);
        return released == null ? 0 : released;
    }

    @PreDestroy
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
