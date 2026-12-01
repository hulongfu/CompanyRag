package com.company.rag.document.pipeline;

import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 发布态自愈收敛器（运行期周期扫描）。
 *
 * <p>修复目标：审批通过后生效阶段（VECTORIZE）因外部 Embedding 调用失败进入 FAILED 的文档，
 * 原先只能靠重启触发启动补偿、且补偿对 FAILED 只告警不重投，发布态会无限期停在
 * PUBLISHING（生效中）。本器在运行期周期扫描这类行并自动重投后置段，带上限防打爆外部 API。</p>
 *
 * <p>判据（三条件缺一不可，与启动补偿 §4.6 的 FAILED 分支同源）：</p>
 * <ul>
 *   <li>{@code state.status = FAILED 且 error_step = VECTORIZE}：生效阶段真失败；</li>
 *   <li>{@code rag_document.publish_status = PUBLISHING}：决策已提交但从未生效，重投语义正确
 *       （applyResult 对已达成目标态幂等放行，重投不会造成非法状态迁移）；</li>
 *   <li>{@code update_time} 超过冷却期：避开人工 retryStep 的竞争窗口，也满足启动补偿类注释
 *       对周期化扫描「必须加 update_time 护栏」的前置要求。</li>
 * </ul>
 *
 * <p>自愈上限由 {@code retry_count} 列承载（此前为死列，本器是首个写入方）：CAS 抢占时 +1，
 * 达上限后不再自动重投、永久留人工 retryStep——坏文档不会无限重试打外部 Embedding API。
 * 上限的成立依赖 {@link PipelineStepExecutorTemplate#pushState} 不再清零 retry_count。</p>
 *
 * <p>并发安全：重投前用条件 UPDATE（status='FAILED' AND retry_count&lt;max 时置 VECTORIZING）
 * 抢占任务，rows=0 说明人工 retryStep 或另一实例已抢先，本器让路。重投本身复用
 * {@link DocumentPipelineService#resumeVectorize}，再次失败会重新落 FAILED 且保留 retry_count。</p>
 *
 * <p>调度方式仿 {@code ToolApprovalConverger} 自建单线程守护调度器（不依赖 @EnableScheduling）；
 * 扫描与 CAS 更新都必须走 {@code SET app.tenant_id}（RLS 下同启动补偿，否则恒查不到/改不动）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentPublishingSelfHealer {

    private final JdbcTemplate jdbcTemplate;
    private final DocumentPipelineService pipelineService;
    private final MeterRegistry meterRegistry;

    /** 总开关：关闭后回到「仅人工 retryStep」的旧行为。 */
    @Value("${document.pipeline.self-healing.enabled:true}")
    private boolean enabled;

    /** 扫描周期（分钟）。 */
    @Value("${document.pipeline.self-healing.scan-interval-minutes:5}")
    private int scanIntervalMinutes;

    /** 终态冷却（分钟）：FAILED 停留超过该时长才允许自动重投。 */
    @Value("${document.pipeline.self-healing.stale-threshold-minutes:5}")
    private int staleThresholdMinutes;

    /** 自动重投上限：超限永久留人工处理。 */
    @Value("${document.pipeline.self-healing.max-retries:3}")
    private int maxRetries;

    private ScheduledExecutorService scheduler;

    /** 自愈扫描行：FAILED+VECTORIZE+PUBLISHING 的候选任务。 */
    record SelfHealingRow(UUID taskId, Long documentId, Long tenantId, String schema, int retryCount) {
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            log.info("发布态自愈收敛器已关闭（document.pipeline.self-healing.enabled=false）");
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "publishing-self-healer");
            t.setDaemon(true);
            return t;
        });
        long interval = Math.max(1, scanIntervalMinutes);
        scheduler.scheduleWithFixedDelay(this::scanSafely, interval, interval, TimeUnit.MINUTES);
        log.info("发布态自愈收敛器启动 | 周期={}min | 冷却={}min | 上限={}次",
                interval, staleThresholdMinutes, maxRetries);
    }

    @PreDestroy
    void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 调度入口：任何异常都不允许杀死周期任务。包级可见供单测直接驱动。 */
    void scanSafely() {
        try {
            scanOnce();
        } catch (Throwable t) {
            log.warn("发布态自愈扫描异常（下一周期自动重试）：{}", t.getMessage());
        }
    }

    /** 完整一轮扫描：枚举租户 schema → 收集候选行 → 逐行处置。 */
    void scanOnce() {
        for (Map.Entry<String, Long> entry : listTenantSchemas().entrySet()) {
            String schema = entry.getKey();
            Long tenantId = entry.getValue();
            try {
                if (!hasPipelineTable(schema)) {
                    continue;
                }
                for (SelfHealingRow row : collectRows(schema, tenantId)) {
                    dispatch(row);
                }
            } catch (Exception e) {
                log.warn("发布态自愈扫描 schema 失败（跳过，不影响其他租户） | schema={} | error={}",
                        schema, e.getMessage());
            }
        }
    }

    /** 租户 schema 来源与启动补偿一致：public.sys_tenant 登记表（未登记 schema 无租户身份可用）。 */
    private Map<String, Long> listTenantSchemas() {
        return jdbcTemplate.query(
                        "SELECT schema_name, id FROM public.sys_tenant WHERE schema_name LIKE 'tenant\\_%'",
                        (RowMapper<Map.Entry<String, Long>>) (rs, i) ->
                                new AbstractMap.SimpleEntry<>(rs.getString(1), rs.getLong(2)))
                .stream()
                // schema 名白名单校验后才允许拼进 SQL（防注入）
                .filter(e -> e.getKey() != null && e.getKey().startsWith("tenant_"))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a,
                        LinkedHashMap::new));
    }

    private boolean hasPipelineTable(String schema) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = ?",
                Integer.class, schema, "document_pipeline_state");
        return count != null && count > 0;
    }

    /** 收集候选行：生效失败 + 发布态悬空 + 冷却期满 + 未达重试上限。 */
    List<SelfHealingRow> collectRows(String schema, Long tenantId) {
        String sql = "SELECT s.task_id, s.document_id, s.tenant_id, s.retry_count "
                + "FROM " + schema + ".document_pipeline_state s "
                + "JOIN " + schema + ".rag_document d ON d.id = s.document_id "
                + "WHERE s.status = 'FAILED' AND s.error_step = 'VECTORIZE' "
                + "AND d.publish_status = 'PUBLISHING' "
                + "AND s.update_time < now() - make_interval(mins => " + Math.max(1, staleThresholdMinutes) + ") "
                + "AND s.retry_count < " + Math.max(0, maxRetries);
        return onTenantConnection(tenantId, conn -> {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                List<SelfHealingRow> rows = new java.util.ArrayList<>();
                while (rs.next()) {
                    rows.add(new SelfHealingRow((UUID) rs.getObject("task_id"),
                            rs.getLong("document_id"), tenantId, schema, rs.getInt("retry_count")));
                }
                return rows;
            }
        });
    }

    /**
     * 处置单行：内存上限守卫 → CAS 抢占 → 重投后置段。
     *
     * <p>单行失败绝不中断整轮扫描（异常在此兜住并计数）。CAS 与重投之间无需额外心跳：
     * 抢占成功即置 VECTORIZING，重投再失败会由模板落回 FAILED 且 retry_count 已含本次。</p>
     */
    void dispatch(SelfHealingRow row) {
        if (row.retryCount() >= maxRetries) {
            return;
        }
        if (!claim(row)) {
            log.debug("发布态自愈抢占失败（人工 retryStep 或并发实例已接管） | taskId={}", row.taskId());
            return;
        }
        log.warn("发布态自愈：生效失败自动重投后置段 | taskId={} | documentId={} | retryCount={}->{}",
                row.taskId(), row.documentId(), row.retryCount(), row.retryCount() + 1);
        meterRegistry.counter("publishing_self_healing_replay").increment();
        try {
            TenantContextSnapshot.of(row.tenantId(), row.schema()).apply();
            pipelineService.resumeVectorize(row.taskId(), row.tenantId());
        } catch (Exception e) {
            // 重投失败：模板已把状态落回 FAILED（retry_count 保留抢占时的新值），等下一周期或上限
            meterRegistry.counter("publishing_self_healing_failure").increment();
            log.error("发布态自愈重投失败 | taskId={} | documentId={} | error={}",
                    row.taskId(), row.documentId(), e.getMessage());
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * CAS 抢占：FAILED 且未达上限时置 VECTORIZING（顺带清错误信息），返回是否抢到。
     * rows=0 = 人工 retryStep / 另一实例已抢先，本器让路不重复投递。
     */
    private boolean claim(SelfHealingRow row) {
        String sql = "UPDATE " + row.schema() + ".document_pipeline_state "
                + "SET status = 'VECTORIZING', step = 'VECTORIZE', error_step = NULL, error_msg = NULL, "
                + "    retry_count = retry_count + 1, update_time = now() "
                + "WHERE task_id = '" + row.taskId() + "' AND tenant_id = " + row.tenantId() + " "
                + "AND status = 'FAILED' AND retry_count < " + Math.max(0, maxRetries);
        Integer updated = onTenantConnection(row.tenantId(), conn -> {
            try (Statement stmt = conn.createStatement()) {
                return stmt.executeUpdate(sql);
            }
        });
        return updated != null && updated == 1;
    }

    /**
     * 在「已 SET app.tenant_id」的同一连接上执行动作，finally 显式置 0。
     * RLS 下同启动补偿：不设租户身份则 current_tenant_id()=0，查询恒空、更新恒 0 行，自愈静默失效；
     * 不清理则租户身份随连接归还污染其他请求。用 SET 0 而非 RESET：实测 RESET 后 GUC 为空串 ''，
     * current_tenant_id() 的 ''::BIGINT 会抛异常；置 0 是合法且 fail-closed 的空态。
     * taskId 是 UUID、tenantId 是 long，无注入面。
     */
    private <T> T onTenantConnection(Long tenantId, TenantAction<T> action) {
        return jdbcTemplate.execute((ConnectionCallback<T>) conn -> {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SET app.tenant_id = " + tenantId);
            }
            try {
                return action.apply(conn);
            } finally {
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("SET app.tenant_id = 0");
                } catch (SQLException e) {
                    log.warn("自愈连接重置 app.tenant_id=0 失败，连接可能带着租户身份回到连接池 | tenantId={}",
                            tenantId, e);
                }
            }
        });
    }

    @FunctionalInterface
    private interface TenantAction<T> {
        T apply(Connection conn) throws SQLException;
    }
}
