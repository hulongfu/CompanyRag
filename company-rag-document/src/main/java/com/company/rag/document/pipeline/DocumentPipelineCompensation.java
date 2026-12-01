package com.company.rag.document.pipeline;

import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 崩溃补偿（系统启动时执行）。
 *
 * <p>扫描所有 {@code tenant_%} schema 中 document_pipeline_state 的非终态记录
 * （由 {@link PipelineStatus#isTerminal()} 枚举驱动拼出，含 PENDING_APPROVAL），
 * 联表 rag_document 取 publish_status 后按设计 §4.6 分流处置。</p>
 *
 * <p>要点：</p>
 * <ul>
 *   <li><b>必须是 ApplicationRunner，不得改 {@code @Scheduled}</b>：
 *       {@code PUBLISHING + PENDING_APPROVAL}（state 侧）是审批通过后、后置段跑完前的
 *       合法运行时速态，周期扫描会把它误判为悬空。将来若改周期任务，必须加
 *       {@code state.update_time < now() - N 分钟} 护栏。</li>
 *   <li>所有写操作走条件更新（{@code reconcilePublished} 内部 CAS），容忍并发。</li>
 *   <li>联表缺 rag_document 行时 publish_status 为 null，按 {@code NONE} 兜底。</li>
 *   <li>用本地固定线程池限制并发，等待全部结束后返回（run() 同步语义）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentPipelineCompensation implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;
    private final DocumentPipelineProcessor processor;
    /** R12 对账入口（内部发 DocumentEvent(UPDATED) 做缓存失效） */
    private final DocumentPublishService publishService;
    /** R14 后置段重投入口。补偿类是 ApplicationRunner，启动时全部单例已就绪，无构造环风险 */
    private final DocumentPipelineService pipelineService;
    private final MeterRegistry meterRegistry;

    @Value("${document.pipeline.compensate-concurrency:2}")
    private int concurrency;

    /**
     * 补偿扫描行：state 与 rag_document 联表结果，dispatch 的唯一输入。
     *
     * @param hasPendingTicket 该文档是否还有在途（PENDING）审批单。R14 的判据护栏：
     *                         有单说明决策根本还没提交，此时 PUBLISHING 属异常来源，绝不重投。
     */
    record CompensationRow(UUID taskId, Long documentId, Long tenantId, String schema,
                           String status, String step, String filePath, String publishStatus,
                           boolean hasPendingTicket) {
    }

    @Override
    public void run(ApplicationArguments args) {
        log.info("启动文档管道崩溃补偿扫描");
        long started = System.currentTimeMillis();

        Map<String, Long> schemas = listTenantSchemas();
        int total = 0;
        for (Map.Entry<String, Long> entry : schemas.entrySet()) {
            String schema = entry.getKey();
            // 部分 tenant schema（如测试遗留 schema、V4 迁移后新建的 schema）可能尚无 document_pipeline_state 表，
            // 只对已建表的 schema 执行崩溃补偿，缺失表时跳过，避免整体启动失败。
            if (!hasPipelineTable(schema)) {
                log.info("跳过崩溃补偿 schema={}：无 document_pipeline_state 表", schema);
                continue;
            }
            List<CompensationRow> rows = collectRows(schema, entry.getValue(),
                    canCheckApprovalTicket(schema));
            total += rows.size();
            executeWithConcurrency(rows);
        }

        log.info("文档管道崩溃补偿完成 | schemas={} | rows={} | costMs={}",
                schemas.size(), total, System.currentTimeMillis() - started);
    }

    /**
     * 列出待补偿的租户 schema 及其租户 ID。
     *
     * <p>必须从 {@code public.sys_tenant} 取而不是扫 information_schema：rag_document 与
     * document_pipeline_state 都开了 RLS（策略 {@code tenant_id = current_tenant_id()}），
     * 补偿走 JdbcTemplate 直连、不经过 MyBatis 的 TenantSchemaInterceptor，连接上的
     * {@code app.tenant_id} 为空会让 current_tenant_id() 落到 0，把每一行都过滤掉——
     * 扫描恒为 rows=0，崩溃补偿静默失效。因此扫描必须以「schema + 该 schema 所属 tenant_id」
     * 为最小单位，未登记在 sys_tenant 的遗留 schema 无租户身份可用，直接跳过。</p>
     */
    private Map<String, Long> listTenantSchemas() {
        // 注意：信息模式扫描不允许参数化占位符在此重载下被绑定，故用转义字面量匹配（_ 为 LIKE 单字符通配需转义 \_）
        return jdbcTemplate.query(
                        "SELECT schema_name, id FROM public.sys_tenant WHERE schema_name LIKE 'tenant\\_%'",
                        (rs, i) -> new AbstractMap.SimpleEntry<>(rs.getString(1), rs.getLong(2)))
                .stream()
                // schema 名白名单校验后才允许拼进 SQL（防注入）
                .filter(e -> e.getKey() != null && e.getKey().startsWith("tenant_"))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a,
                        LinkedHashMap::new));
    }

    /**
     * 判断指定 schema 是否已建 document_pipeline_state 表，避免对缺失该表的 schema 执行补偿导致启动失败。
     */
    private boolean hasPipelineTable(String schema) {
        return hasTable(schema, "document_pipeline_state");
    }

    private boolean hasTable(String schema, String table) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = ?",
                Integer.class, schema, table);
        return count != null && count > 0;
    }

    /**
     * 能否用审批单交叉校验 R14 判据。
     *
     * <p>document_id 列由 V6 迁移补加，未跑该迁移的遗留 schema 上引用它会让整轮补偿扫描直接报错，
     * 因此表与列都要确认存在。</p>
     */
    private boolean canCheckApprovalTicket(String schema) {
        if (!hasTable(schema, "workflow_approval_task")) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = ? "
                        + "AND table_name = 'workflow_approval_task' AND column_name = 'document_id'",
                Integer.class, schema);
        return count != null && count > 0;
    }

    /** 非终态集合由枚举驱动拼出，避免 SQL 字符串与 PipelineStatus 漂移（S2'）。 */
    static String nonTerminalInList() {
        return Arrays.stream(PipelineStatus.values())
                .filter(s -> !s.isTerminal())
                .map(s -> "'" + s.name() + "'")
                .collect(Collectors.joining(","));
    }

    /**
     * 收集单个 schema 下待处置的补偿行。包级可见：真库 IT 需直接验证 has_pending_ticket 子查询的取值
     * （单测只能 mock 结果集，证明不了 SQL 正确）。
     *
     * @param canCheckTicket 该 schema 能否用 workflow_approval_task 交叉校验（见 {@link #canCheckApprovalTicket}）。
     *                       不能时按「无在途审批单」处理，保持 R14 原有行为。
     */
    List<CompensationRow> collectRows(String schema, Long tenantId, boolean canCheckTicket) {
        // 联表 rag_document 取 publish_status：§4.6 的所有分流分支都依赖它，不联表则分流无法实现。
        // 联表同时带出 file_path，消掉原先逐行 selectById 的 N+1 查询。
        // UNION ALL 显式带出两类终态对账行（R12 的 SUCCESS+status=2+PUBLISHING、FAILED+PUBLISHING 告警行），
        // 因为终态不在非终态集合内（§4.6「扫描分两类」）。
        // has_pending_ticket 用 EXISTS 带出「本文档是否还有 PENDING 审批单」，是 R14 的判据护栏：
        // 只靠 pipeline + publish_status 无法区分「决策已提交」与「决策未提交但发布态被异常改写」。
        String nonTerminal = nonTerminalInList();
        String pendingTicket = canCheckTicket
                ? "(SELECT COUNT(*) FROM " + schema + ".workflow_approval_task t"
                  + " WHERE t.document_id = s.document_id AND t.status = 'PENDING') > 0"
                : "FALSE";
        String sql = "SELECT s.task_id, s.document_id, s.tenant_id, s.status, s.step, "
                + "       d.file_path, d.publish_status, d.status AS doc_status, "
                + "       " + pendingTicket + " AS has_pending_ticket "
                + "FROM " + schema + ".document_pipeline_state s "
                + "LEFT JOIN " + schema + ".rag_document d ON d.id = s.document_id "
                + "WHERE s.status IN (" + nonTerminal + ") "
                + "UNION ALL "
                + "SELECT s.task_id, s.document_id, s.tenant_id, s.status, s.step, "
                + "       d.file_path, d.publish_status, d.status AS doc_status, "
                + "       " + pendingTicket + " AS has_pending_ticket "
                + "FROM " + schema + ".document_pipeline_state s "
                + "JOIN " + schema + ".rag_document d ON d.id = s.document_id "
                + "WHERE s.status = 'SUCCESS' AND d.status = 2 AND d.publish_status = 'PUBLISHING' "
                + "UNION ALL "
                + "SELECT s.task_id, s.document_id, s.tenant_id, s.status, s.step, "
                + "       d.file_path, d.publish_status, d.status AS doc_status, "
                + "       " + pendingTicket + " AS has_pending_ticket "
                + "FROM " + schema + ".document_pipeline_state s "
                + "JOIN " + schema + ".rag_document d ON d.id = s.document_id "
                + "WHERE s.status = 'FAILED' AND d.publish_status = 'PUBLISHING'";
        // SET app.tenant_id 与查询必须在同一连接上执行（ConnectionCallback），否则 SET 落到池里另一条连接，
        // 扫描仍被 RLS 全量过滤；finally 里必须显式 SET app.tenant_id = 0：连接归还池后会带着租户身份被复用，
        // 残留值会让后续别的租户请求读到错误数据。不能用 RESET：实测 RESET 后 GUC 为空串 ''，
        // current_tenant_id() 的 ''::BIGINT 会抛异常；置 0 是合法且 fail-closed 的空态。
        // tenantId 是 long，不存在注入面。
        return jdbcTemplate.execute((ConnectionCallback<List<CompensationRow>>) conn -> {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SET app.tenant_id = " + tenantId);
            }
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                List<CompensationRow> rows = new java.util.ArrayList<>();
                while (rs.next()) {
                    rows.add(new CompensationRow(
                            (UUID) rs.getObject("task_id"),
                            rs.getLong("document_id"),
                            rs.getLong("tenant_id"),
                            schema,
                            rs.getString("status"),
                            rs.getString("step"),
                            rs.getString("file_path"),
                            rs.getString("publish_status"),
                            rs.getBoolean("has_pending_ticket")));
                }
                return rows;
            } finally {
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("SET app.tenant_id = 0");
                } catch (SQLException e) {
                    log.warn("补偿连接重置 app.tenant_id=0 失败，连接可能带着租户身份回到连接池 | schema={}", schema, e);
                }
            }
        });
    }

    /** 以固定并发上限执行补偿行，等待全部结束后返回（run() 同步语义，避免启动初始化时后台任务与补偿并发）。 */
    private void executeWithConcurrency(List<CompensationRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        int threads = Math.max(1, Math.min(concurrency, rows.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (CompensationRow row : rows) {
            pool.submit(() -> dispatch(row));
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(10, TimeUnit.MINUTES)) {
                log.warn("补偿任务未在限期内完成 | rows={}", rows.size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("补偿执行被中断", e);
        }
    }

    /**
     * 按设计 §4.6 分流表处置单行（一行不多一行不少）。
     *
     * <p>单个文档失败不得中断整轮补偿；异常在此层兜住并计数。</p>
     */
    void dispatch(CompensationRow row) {
        try {
            PipelineStatus status = PipelineStatus.valueOf(row.status());
            // LEFT JOIN 缺 rag_document 行时按 NONE 走兜底分支（文档已删的行在前置段重放里自行清理）
            String publishStatus = row.publishStatus() == null ? DocumentPublishService.NONE : row.publishStatus();

            if (status == PipelineStatus.SUCCESS) {
                // R12 对账：向量已写、发布态悬空。reconcilePublished 幂等（并发下 false 即已被他人修好）
                // 必须先 apply 快照：reconcilePublished 走 MyBatis，TenantSchemaInterceptor 读 ThreadLocal
                // 组 search_path；补偿线程不 apply 会被拦截器落到 search_path=public → rag_document 不存在，
                // UPDATE 报错被本方法 catch 吞掉，对账静默失效（与 runPostFlow 同一约束）。
                try {
                    TenantContextSnapshot.of(row.tenantId(), row.schema()).apply();
                    boolean fixed = publishService.reconcilePublished(row.documentId(), row.tenantId());
                    log.warn("启动对账：SUCCESS 但发布态悬空 PUBLISHING | documentId={} | 本次修复={}",
                            row.documentId(), fixed);
                } finally {
                    TenantContext.clear();
                }
                return;
            }
            if (status == PipelineStatus.FAILED) {
                meterRegistry.counter("approval_publishing_failed").increment();
                log.warn("生效阶段真失败，留人工 retryStep | taskId={} | documentId={} | errorStep={}",
                        row.taskId(), row.documentId(), row.step());
                return;
            }
            if (status == PipelineStatus.PENDING_APPROVAL) {
                if (DocumentPublishService.PUBLISHING.equals(publishStatus)) {
                    if (row.hasPendingTicket()) {
                        // 审批单还在 PENDING ⇒ 决策根本没提交，PUBLISHING 一定来自异常来源
                        // （人工改库、旁路 SQL、未来新增的写入方）。此时重投会跑完向量化并 markPublished，
                        // 使真审批必然撞 PUBLISHED -> PUBLISHING 非法迁移，审批单退化成不可审批的死单。
                        // 交人工审批收敛（applyResult 对已达成目标态幂等放行），补偿一律不动状态。
                        meterRegistry.counter("approval_publishing_with_pending_ticket").increment();
                        log.warn("发布态悬空 PUBLISHING 但审批单仍 PENDING：决策未提交，不自动重投，请完成人工审批 | "
                                + "taskId={} | documentId={}", row.taskId(), row.documentId());
                        return;
                    }
                    log.warn("R14 悬空 PUBLISHING：决策已提交但后置段未跑，自动重投 | taskId={} | documentId={}",
                            row.taskId(), row.documentId());
                    runPostFlow(row);
                } else if (!DocumentPublishService.PENDING_APPROVAL.equals(publishStatus)) {
                    log.warn("待审批态但发布态为 {}（可能发事件前崩溃），不自动改状态，请人工送审或删除 | taskId={}",
                            publishStatus, row.taskId());
                } else {
                    // R1 可发现性：等人工审批的悬挂任务，指标 + 日志可见
                    meterRegistry.counter("approval_state_without_ticket").increment();
                    log.warn("等待人工审批，跳过 | taskId={} | documentId={}", row.taskId(), row.documentId());
                }
                return;
            }
            if (status == PipelineStatus.VECTORIZING) {
                runPostFlow(row);   // 进程崩溃遗留，VectorizeStep 有 ON CONFLICT DO NOTHING，重放安全
                return;
            }
            runPreFlow(row);        // PENDING/PARSING/CHUNKING/RAG_INGEST：前置段未完成，沿用既有全流程重跑
        } catch (Exception e) {
            log.error("补偿分流处置失败 | taskId={} | documentId={} | error={}",
                    row.taskId(), row.documentId(), e.getMessage(), e);
        }
    }

    /**
     * 后置段重投：直连 pipelineService.resumeVectorize，<b>刻意绕过 submitVectorize/线程池队列</b>。
     *
     * <p>原因：R14 要修的正是「投递被队列拒绝导致永不重投」。补偿已在自己的固定线程池里，
     * 再入管道队列等于把同一个失败点（队列满 → RejectedExecutionException）搬回来一次。</p>
     *
     * <p>必须先 apply 快照：resumeVectorize 内会取 {@code TenantContext.getSchema()} 组 expectedSchema
     * 并走 assertFailClosed 双校验，补偿线程不 apply 必抛。</p>
     */
    private void runPostFlow(CompensationRow row) {
        TenantContextSnapshot snapshot = TenantContextSnapshot.of(row.tenantId(), row.schema());
        try {
            snapshot.apply();
            pipelineService.resumeVectorize(row.taskId(), row.tenantId());
        } finally {
            TenantContext.clear();
        }
    }

    /** 前置段重放：沿用既有 processor.processTask 路径（它自己会 apply 快照并 clear）。 */
    private void runPreFlow(CompensationRow row) {
        PipelineTask task = PipelineTask.builder()
                .taskId(row.taskId())
                .documentId(row.documentId())
                .tenantId(row.tenantId())
                .expectedSchema(row.schema())
                .fileRef(row.filePath())
                .tenantSnapshot(TenantContextSnapshot.of(row.tenantId(), row.schema()))
                .build();
        processor.processTask(task);
    }
}
