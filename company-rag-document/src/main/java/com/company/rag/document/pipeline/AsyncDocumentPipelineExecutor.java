package com.company.rag.document.pipeline;

import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 文档入库管道异步执行器。
 *
 * <p>任务提交到 {@link DocumentPipelineExecutor} 线程池执行，processor 负责分步流转。</p>
 *
 * <ul>
 *   <li>{@code submit} 入队后立刻返回（不阻塞），队列满时由线程池的 AbortPolicy 抛异常。</li>
 *   <li>{@code @PreDestroy} 优雅关闭：拒绝新任务，等待在跑/排队任务完成后关闭，避免进程退出时丢任务。</li>
 * </ul>
 */
@Slf4j
@Component
public class AsyncDocumentPipelineExecutor {

    private final ThreadPoolTaskExecutor executor;
    private final DocumentPipelineProcessor processor;
    /** 后置段执行入口。用 ObjectProvider 延迟取，破 Service ↔ Executor 构造环 */
    private final ObjectProvider<DocumentPipelineService> pipelineServiceProvider;

    public AsyncDocumentPipelineExecutor(
            @Qualifier("documentPipelineExecutor") ThreadPoolTaskExecutor executor,
            DocumentPipelineProcessor processor,
            ObjectProvider<DocumentPipelineService> pipelineServiceProvider) {
        this.executor = executor;
        this.processor = processor;
        this.pipelineServiceProvider = pipelineServiceProvider;
    }

    /**
     * 提交一条管道任务异步执行。
     *
     * @param task 任务载荷（上传请求线程构造）
     * @throws java.util.concurrent.RejectedExecutionException 线程池队列满时
     */
    public void submit(PipelineTask task) {
        executor.submit(() -> {
            try {
                processor.processTask(task);
            } catch (Throwable t) {
                // 处理器内部已兜底到终态；此处仅为防止未被捕获的异常导致线程池日志污染
                log.error("处理文档管道任务失败 | taskId={} | documentId={} | error={}",
                        task.getTaskId(), task.getDocumentId(), t.getMessage(), t);
            }
        });
    }

    /**
     * 提交「后置段」（审批通过后的向量化）异步执行。
     *
     * <p>与 {@link #submit} 的两点关键差异：</p>
     * <ol>
     *   <li><b>入队调用不得 catch 吞 {@code RejectedExecutionException}</b>：队列满必须让调用方（afterCommit）
     *       感知，否则 R10 补偿永不触发。注意 {@link #submit} 的 try/catch(Throwable) 在 worker lambda 内部，
     *       本方法的入队调用在其外围，不得再加 catch。</li>
     *   <li>worker 线程内必须先 {@code snapshot.apply()} 再执行：resumeVectorize 走 assertFailClosed
     *       （ThreadLocal schema 与 current_schema() 双校验），管道线程池没有缺省租户上下文，不 apply 必抛。</li>
     * </ol>
     */
    public void submitPostFlow(UUID taskId, Long tenantId, TenantContextSnapshot snapshot) {
        executor.submit(() -> {
            try {
                snapshot.apply();
                pipelineServiceProvider.getObject().resumeVectorize(taskId, tenantId);
            } catch (Throwable t) {
                // 后置段失败已由模板落 FAILED + publish_status 停在 PUBLISHING 作为可观测标记，此处只记日志
                log.error("后置向量化执行失败 | taskId={} | tenantId={} | error={}", taskId, tenantId, t.getMessage(), t);
            } finally {
                TenantContext.clear();
            }
        });
    }

    /**
     * 优雅关闭：拒绝新任务并等待已提交任务执行完毕。
     * 应用退出时调用，避免异步管道在进程关闭瞬间丢失在跑任务。
     */
    @PreDestroy
    public void shutdown() {
        log.info("关闭文档管道线程池，等待在跑任务完成");
        executor.shutdown();
    }
}