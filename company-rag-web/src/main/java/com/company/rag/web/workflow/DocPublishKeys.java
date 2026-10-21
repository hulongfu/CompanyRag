package com.company.rag.web.workflow;

/**
 * 文档发布审批工作流的业务状态键（与通用底座的 {@code WorkflowKeys} 区分，仅本图使用）。
 */
public final class DocPublishKeys {

    /**
     * 待发布文档 ID，由业务方在 start 的 initState 中传入。
     * 注意：workflow 模块因依赖方向不能引用本类，按同名字面量 "documentId" 读取以回填审批单，改名需两侧同步。
     */
    public static final String DOCUMENT_ID = "documentId";

    /** 管道任务 ID（UUID 字符串），由送审入口传入；审批通过后置段据此续跑向量化 */
    public static final String TASK_ID = "pipelineTaskId";

    private DocPublishKeys() {
    }
}
