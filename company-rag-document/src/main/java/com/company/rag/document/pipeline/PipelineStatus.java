package com.company.rag.document.pipeline;

/**
 * 文档入库管道分步状态枚举（对应 document_pipeline_state.status）。
 *
 * <p>承载比 rag_document.status(0/1/2/-1) 更细的分段进度，供状态查询与崩溃恢复续跑使用。</p>
 *
 * <p><b>终态仅 SUCCESS / FAILED</b>（见 {@link #isTerminal()}）；其余全部为非终态，
 * 其中 {@link #PENDING_APPROVAL} 表示前置段已完成、等待人工审批且<b>尚未向量化</b>，
 * 属于崩溃恢复的扫描范围（是否重投由其 publish_status 二次判定，见设计 §4.6）。</p>
 */
public enum PipelineStatus {

    /** 已受理，等待执行 */
    PENDING,
    /** 解析中（Tika 文本提取） */
    PARSING,
    /** 切分中（生成 doc_chunk） */
    CHUNKING,
    /** chunk 落库中 */
    RAG_INGEST,
    /** 前置段完成，等待人工审批（尚未向量化，检索不可见） */
    PENDING_APPROVAL,
    /** 向量化中（PGVector 入库） */
    VECTORIZING,
    /** 成功（终态） */
    SUCCESS,
    /** 失败（终态） */
    FAILED;

    /** 是否为终态（SUCCESS/FAILED）。非终态即崩溃恢复需扫描的状态。 */
    public boolean isTerminal() {
        return this == SUCCESS || this == FAILED;
    }
}
