package com.company.rag.document.pipeline;

/**
 * 文档入库管道任务处理器。
 *
 * <p>由 {@link AsyncDocumentPipelineExecutor} 的 worker 线程调用，负责单条任务的完整分步流转
 * （状态推进 + 每步独立事务 + 租户恢复 + 重试）。具体流转逻辑由 T4 的实现
 * （{@code PipelineStepExecutorTemplate}）提供。</p>
 */
public interface DocumentPipelineProcessor {

    /**
     * 执行一条管道任务（阻塞直到终态或重试耗尽）。
     *
     * @param task 待执行任务
     */
    void processTask(PipelineTask task);

    /**
     * 执行后置段（审批通过后的向量化）并收尾。
     * 与 {@link #processTask} 的区别：不重跑前置段，成功置 SUCCESS 并上架；失败置 FAILED 后异常上抛。
     *
     * @return 终态；文档已被删除时返回 null
     */
    PipelineStatus processPostFlow(PipelineTask task);
}