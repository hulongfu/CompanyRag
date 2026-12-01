package com.company.rag.document.pipeline;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.company.rag.common.event.DocumentChunkReadyEvent;
import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 文档入库管道执行模板（{@link DocumentPipelineProcessor} 的实现）。
 *
 * <p>编排四步骤，承担横切职责：</p>
 * <ul>
 *   <li>租户恢复：worker 线程执行前用任务携带的快照恢复 TenantContext（ThreadLocal + MDC）。</li>
 *   <li>fail-closed 双校验：ThreadLocal schema 与 {@code current_schema()} 必须等于期望 schema，防止越权写其他租户。</li>
 *   <li>状态机推进：每步独立落库，成功后推进 document_pipeline_state；全部成功置 SUCCESS。</li>
 *   <li>重试：切分/入库/向量化按策略失败重试；解析不重试。</li>
 *   <li>删除竞态：捕获 {@link PipelineNotFoundAfterDelete} 后清理状态记录并终止，不置 FAILED。</li>
 *   <li>边界清理：finally 中清理当前线程的 TenantContext。</li>
 * </ul>
 */
@Slf4j
@Component
public class PipelineStepExecutorTemplate implements DocumentPipelineProcessor {

    private final DocumentPipelineStateMapper stateMapper;
    /** 同步 rag_document 的 ETL 粗粒度状态与错误详情（与 state 表双写，失败不影响管道主流程） */
    private final DocumentMapper documentMapper;
    private final DocumentPipelineRecover recover;
    private final JdbcTemplate jdbcTemplate;
    private final DocumentPipelineStep parseStep;
    private final DocumentPipelineStep chunkStep;
    private final DocumentPipelineStep ingestStep;
    private final DocumentPipelineStep vectorizeStep;
    /** 发布态唯一写入口：前置段末端 markPendingApproval / 免审末端 markPublished */
    private final DocumentPublishService publishService;
    /** 前置段就绪事件发布（仅审批开关开启时发） */
    private final ApplicationEventPublisher eventPublisher;
    /** 主链路可观测性指标（R10）：只记录，不参与任何业务判定 */
    private final DocumentPipelineMetrics metrics;

    /** 全局审批开关（D1-a）：true=前置段后挂起等审批；false=全自动上架 */
    @Value("${publish.approval.enabled:false}")
    private boolean approvalEnabled;

    public PipelineStepExecutorTemplate(DocumentPipelineStateMapper stateMapper,
                                        DocumentMapper documentMapper,
                                        DocumentPipelineRecover recover,
                                        JdbcTemplate jdbcTemplate,
                                        ParseStepFileRef parseStep,
                                        ChunkStep chunkStep,
                                        IngestStep ingestStep,
                                        VectorizeStep vectorizeStep,
                                        DocumentPublishService publishService,
                                        ApplicationEventPublisher eventPublisher,
                                        DocumentPipelineMetrics metrics) {
        this.stateMapper = stateMapper;
        this.documentMapper = documentMapper;
        this.recover = recover;
        this.jdbcTemplate = jdbcTemplate;
        this.parseStep = parseStep;
        this.chunkStep = chunkStep;
        this.ingestStep = ingestStep;
        this.vectorizeStep = vectorizeStep;
        this.publishService = publishService;
        this.eventPublisher = eventPublisher;
        this.metrics = metrics;
    }

    /** 测试用：覆盖审批开关（生产由 {@code @Value} 注入）。 */
    void setApprovalEnabled(boolean approvalEnabled) {
        this.approvalEnabled = approvalEnabled;
    }

    /**
     * 步骤定义及进入各步骤时应设置的状态（步骤执行前即推进状态）。
     * 顺序与状态机对应：PARSING → CHUNKING → RAG_INGEST → VECTORIZING → SUCCESS。
     */
    private static class Step {
        final DocumentPipelineStep step;
        final PipelineStatus status;

        Step(DocumentPipelineStep step, PipelineStatus status) {
            this.step = step;
            this.status = status;
        }
    }

    @Override
    public void processTask(PipelineTask task) {
        UUID taskId = task.getTaskId();
        TenantContextSnapshot snapshot = task.getTenantSnapshot();
        log.info("开始执行文档管道任务 | taskId={} | documentId={} | schema={}",
                taskId, task.getDocumentId(), task.getExpectedSchema());

        // 前置段：解析→切分→落库（审批模式到此为止；免审模式继续向量化）
        List<Step> preFlow = List.of(
                new Step(parseStep, PipelineStatus.PARSING),
                new Step(chunkStep, PipelineStatus.CHUNKING),
                new Step(ingestStep, PipelineStatus.RAG_INGEST)
        );

        // 用单元素数组做可变持有：runSteps 内部抛异常时，外层 catch 仍能拿到失败的那一步（与原实现等价）
        String[] lastStep = new String[1];

        try {
            if (snapshot == null) {
                throw new IllegalStateException("任务缺少租户上下文快照");
            }
            snapshot.apply();
            assertFailClosed(task);

            // 确保状态记录存在（首次为 PENDING）；sync 语义下上传请求已插入，此处幂等兜底
            ensureState(task);

            runSteps(task, preFlow, lastStep);

            if (approvalEnabled) {
                // 审批模式：先落执行进度、再写权威发布态、最后发通知（顺序不可反，见设计 §4.2）。
                // 不置 SUCCESS/FAILED —— 终态由 resumeVectorize 完成后收尾。
                pushState(task, taskId, PipelineStatus.PENDING_APPROVAL, ingestStep.name());
                publishService.markPendingApproval(task.getDocumentId(), task.getTenantId());
                eventPublisher.publishEvent(new DocumentChunkReadyEvent(this, taskId,
                        task.getDocumentId(), task.getTenantId(), task.getFileName(), task.getExpectedSchema()));
                log.info("前置段完成，等待发布审批 | taskId={} | documentId={}", taskId, task.getDocumentId());
                return;
            }

            // 免审模式：继续向量化并直接上架
            runSteps(task, List.of(new Step(vectorizeStep, PipelineStatus.VECTORIZING)), lastStep);
            success(task, taskId);
            // 默认模式也必须写权威发布态，否则删除保护与前端发布列据 NONE 会误判（修 S3）
            publishService.markPublished(task.getDocumentId(), task.getTenantId());
            // 必须是 try 块最后一条语句：放在 success(...) 之后会让 markPublished 失败也被记成 success
            metrics.recordTask(DocumentPipelineMetrics.OUTCOME_SUCCESS);
        } catch (PipelineNotFoundAfterDelete e) {
            // 文档已被删除：清理管道状态记录，不标记失败（避免 FAILED 残留误导）
            log.warn("文档已删除，清理管道状态 | taskId={} | reason={}", taskId, e.getMessage());
            stateMapper.deleteById(taskId);
            metrics.recordTask(DocumentPipelineMetrics.OUTCOME_ABORTED);
        } catch (Exception e) {
            log.error("文档管道任务失败 | taskId={} | documentId={} | error={}",
                    taskId, task.getDocumentId(), e.getMessage(), e);
            fail(task, taskId, lastStep[0], e);
            metrics.recordTask(DocumentPipelineMetrics.OUTCOME_FAILED);
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 顺序执行一段步骤：进入每步前先落库该步状态，再执行。
     *
     * <p>行为与原 processTask 内联循环逐行等价——解析不重试，其余走 {@code recover.executeWithRetry}；
     * 失败时把失败步骤写回 {@code lastStep[0]}，供外层 catch 定位 error_step。</p>
     */
    private void runSteps(PipelineTask task, List<Step> steps, String[] lastStep) {
        UUID taskId = task.getTaskId();
        for (Step flowStep : steps) {
            lastStep[0] = flowStep.step.name();
            pushState(task, taskId, flowStep.status, lastStep[0]);

            boolean vectorize = flowStep.step == vectorizeStep;
            // 计时起点在 pushState 之后：_sum 只含步骤业务耗时，不含状态落库耗时（见 recordStep javadoc）
            long startedAt = System.nanoTime();
            try {
                if (flowStep.step == parseStep) {
                    // 解析不重试
                    flowStep.step.execute(task);
                } else {
                    recover.executeWithRetry(flowStep.step.name(), vectorize,
                            () -> { flowStep.step.execute(task); return null; });
                }
                metrics.recordStep(flowStep.step.name(), DocumentPipelineMetrics.OUTCOME_SUCCESS,
                        Duration.ofNanos(System.nanoTime() - startedAt));
            } catch (PipelineNotFoundAfterDelete e) {
                // 删除竞态分支必须排在下面的 RuntimeException 分支之前：前者是后者子类，顺序反了会被记成 failed
                metrics.recordStep(flowStep.step.name(), DocumentPipelineMetrics.OUTCOME_ABORTED,
                        Duration.ofNanos(System.nanoTime() - startedAt));
                throw e;
            } catch (RuntimeException e) {
                metrics.recordStep(flowStep.step.name(), DocumentPipelineMetrics.OUTCOME_FAILED,
                        Duration.ofNanos(System.nanoTime() - startedAt));
                throw e;
            }
        }
    }

    /**
     * 执行后置段（审批通过后的向量化）并收尾。
     *
     * <p>与 {@link #processTask} 的差异：不重跑前置段；成功后置 SUCCESS 并 markPublished；
     * <b>失败时置 FAILED 后向上抛</b>（调用方是异步线程，异常落管道线程日志；
     * publish_status 停在 PUBLISHING 即「生效失败」的可观测标记，人工走 retryStep 恢复）。</p>
     */
    @Override
    public PipelineStatus processPostFlow(PipelineTask task) {
        UUID taskId = task.getTaskId();
        String[] lastStep = new String[1];
        try {
            TenantContextSnapshot snapshot = task.getTenantSnapshot();
            if (snapshot == null) {
                throw new IllegalStateException("任务缺少租户上下文快照");
            }
            snapshot.apply();
            assertFailClosed(task);
            ensureState(task);
            runSteps(task, List.of(new Step(vectorizeStep, PipelineStatus.VECTORIZING)), lastStep);
            success(task, taskId);
            publishService.markPublished(task.getDocumentId(), task.getTenantId());
            // 必须是 return 前最后一步：放在 success(...) 之后会让 markPublished 失败也被记成 success
            metrics.recordTask(DocumentPipelineMetrics.OUTCOME_SUCCESS);
            return PipelineStatus.SUCCESS;
        } catch (PipelineNotFoundAfterDelete e) {
            log.warn("文档已删除，清理管道状态（后置段） | taskId={} | reason={}", taskId, e.getMessage());
            stateMapper.deleteById(taskId);
            metrics.recordTask(DocumentPipelineMetrics.OUTCOME_ABORTED);
            return null;
        } catch (Exception e) {
            log.error("后置段失败 | taskId={} | documentId={} | error={}",
                    taskId, task.getDocumentId(), e.getMessage(), e);
            fail(task, taskId, lastStep[0], e);
            metrics.recordTask(DocumentPipelineMetrics.OUTCOME_FAILED);
            throw e instanceof RuntimeException re ? re : new IllegalStateException(e);
        } finally {
            // 与 submitPostFlow 的 finally 重复但无害（clear() 幂等）；保留是为了让本方法被同步调用（测试/补偿）时同样安全
            TenantContext.clear();
        }
    }

    // ---------------- 横切工具方法 ----------------

    /**
     * fail-closed：ThreadLocal 记录的 schema 与数据库 {@code current_schema()} 都必须等于任务期望 schema。
     * 任一不符立即抛异常终止，防止在错误租户下写数据。
     */
    private void assertFailClosed(PipelineTask task) {
        String threadSchema = TenantContext.getSchema();
        if (threadSchema == null || !threadSchema.equals(task.getExpectedSchema())) {
            throw new IllegalStateException(
                    "租户上下文 schema 不符 | expected=" + task.getExpectedSchema() + " | actual=" + threadSchema);
        }
        String dbSchema = jdbcTemplate.queryForObject("SELECT current_schema()", String.class);
        if (dbSchema == null || !dbSchema.equals(task.getExpectedSchema())) {
            throw new IllegalStateException(
                    "数据库 current_schema() 不符 | expected=" + task.getExpectedSchema() + " | actual=" + dbSchema);
        }
    }

    private void ensureState(PipelineTask task) {
        if (stateMapper.selectById(task.getTaskId()) == null) {
            DocumentPipelineState s = new DocumentPipelineState();
            s.setTaskId(task.getTaskId());
            s.setDocumentId(task.getDocumentId());
            s.setTenantId(task.getTenantId());
            s.setStep(parseStep.name());
            s.setStatus(PipelineStatus.PENDING.name());
            s.setRetryCount(0);
            s.setCreateTime(LocalDateTime.now());
            s.setUpdateTime(LocalDateTime.now());
            stateMapper.insert(s);
        }
    }

    private void pushState(PipelineTask task, UUID taskId, PipelineStatus status, String step) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(taskId);
        s.setDocumentId(task.getDocumentId());
        s.setTenantId(task.getTenantId());
        s.setStep(step);
        s.setStatus(status.name());
        // 注意：不得在这里清零 retry_count —— 该列由发布态自愈收敛器承载「生效失败自动重投上限」，
        // 每步推进都清零会让上限永远达不到，坏文档无限重试打外部 Embedding API。
        s.setUpdateTime(LocalDateTime.now());
        // 按主键精确更新（避免整表/其他行误更）
        stateMapper.updateById(s);
        // error_* 需单独清空：updateById 跳过 null 字段，setErrorStep(null) 写不进库
        stateMapper.update(null, clearErrors(taskId));
    }

    private void success(PipelineTask task, UUID taskId) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(taskId);
        s.setDocumentId(task.getDocumentId());
        s.setTenantId(task.getTenantId());
        s.setStep(vectorizeStep.name());
        s.setStatus(PipelineStatus.SUCCESS.name());
        s.setRetryCount(0);
        s.setUpdateTime(LocalDateTime.now());
        // 成功是终态：error_step/error_msg 必须清空，否则补跑成功后 /api/document/status
        // 仍返回上一轮的熔断/重试错误，前端会显示「已完成但报错」
        stateMapper.updateById(s);
        stateMapper.update(null, clearErrors(taskId));
        syncDocState(task.getDocumentId(), task.getTenantId(), 2, null);
    }

    /**
     * 进入新步骤或成功收尾时清空错误列。
     *
     * <p>MyBatis-Plus 的 updateById 默认跳过 null 字段，setErrorStep(null) 写不进库，
     * 必须用 UpdateWrapper 的 set 显式写 null。</p>
     *
     * <p>用列名字符串而非 Lambda：LambdaUpdateWrapper 依赖 TableInfo 的 lambda 缓存，
     * 纯 Mockito 单测（不启动 MyBatis）里未注册会抛 "can not find lambda cache"。</p>
     */
    private UpdateWrapper<DocumentPipelineState> clearErrors(UUID taskId) {
        return new UpdateWrapper<DocumentPipelineState>()
                .eq("task_id", taskId)
                .set("error_step", null)
                .set("error_msg", null);
    }

    /**
     * 同步 rag_document 的 ETL 粗粒度状态与错误详情。
     *
     * <p>用 UpdateWrapper 显式 set 才能写入 null（updateById 会跳过 null 字段）；
     * 第一参传 null 而非 new Document()，避免 MP 默认 NOT_NULL 策略误覆写 publish_status。
     * 双写失败只记 warn，不影响管道主流程——state 表仍是权威进度源。</p>
     */
    private void syncDocState(Long docId, Long tenantId, int status, String errorMsg) {
        try {
            documentMapper.update(null, new UpdateWrapper<Document>()
                    .eq("id", docId)
                    .eq("tenant_id", tenantId)
                    .set("status", status)
                    .set("error_msg", errorMsg)
                    .set("update_time", LocalDateTime.now()));
        } catch (Exception ex) {
            log.warn("同步 doc 状态失败（不影响管道主流程） | documentId={} tenantId={} status={}",
                    docId, tenantId, status, ex);
        }
    }

    private void fail(PipelineTask task, UUID taskId, String lastStep, Exception e) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(taskId);
        s.setDocumentId(task.getDocumentId());
        s.setTenantId(task.getTenantId());
        s.setStatus(PipelineStatus.FAILED.name());
        s.setStep(lastStep);
        s.setErrorStep(lastStep);
        s.setErrorMsg(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        s.setUpdateTime(LocalDateTime.now());
        stateMapper.updateById(s);
        syncDocState(task.getDocumentId(), task.getTenantId(), -1, s.getErrorMsg());
    }
}