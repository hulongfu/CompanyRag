package com.company.rag.document.pipeline;

import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

/**
 * 文档管道服务：上传落盘提交、状态查询、失败补跑。
 */
public interface DocumentPipelineService {

    /**
     * 上传文档：校验大小 → 落盘临时文件 → 建文档记录 → 写 PENDING 状态 → 提交异步管道 → 返回 taskId。
     *
     * @param file     上传文件
     * @param tenantId 租户 ID
     * @return 管道任务 ID
     */
    UUID submitUpload(MultipartFile file, Long tenantId);

    /**
     * 查询管道任务状态（跨租户不可见：非本租户 taskId 返回 null）。
     */
    PipelineStatusVO getStatus(UUID taskId, Long tenantId);

    /**
     * 文档列表状态视图：两次查询（文档 + 管道 state）在 Java 侧按 document_id 装配。
     *
     * <p>跨租户过滤由查询条件保证；无文档的租户直接返回空列表，不发起 state 查询
     * （避免 MyBatis-Plus 3.5.9 对空集合生成 {@code IN ()} 触发 PostgreSQL 语法错误）。</p>
     */
    List<DocumentStatusVO> listStatuses(Long tenantId);

    /**
     * 文档列表分页 + 筛选视图。与 {@link #listStatuses(Long)} 共用同一套状态装配逻辑，
     * 仅查询范围不同（LIMIT/OFFSET 由 Service 手写，项目未启用分页插件）。
     *
     * @param page           页码，从 1 开始；小于 1 回落为 1
     * @param size           每页条数；大于 200 收敛到 200，防一次拉全表
     * @param keyword        文件名模糊匹配，空白视为不过滤
     * @param pipelineStatus 管道状态精确匹配（null/空白视为不过滤）
     * @param publishStatus  发布审批态精确匹配（null/空白视为不过滤）
     */
    DocumentPageVO pageStatuses(Long tenantId, int page, int size,
                                String keyword, String pipelineStatus, String publishStatus);

    /**
     * 失败补跑：仅 FAILED 状态可重跑，幂等重放整条管道（已成功的 chunk/向量跳过）。
     *
     * @throws IllegalStateException 非 FAILED 或不属于当前租户时
     */
    void retryStep(UUID taskId, Long tenantId);

    /**
     * 后置段入口：审批通过后执行向量化并收尾为已发布。
     *
     * @param tenantId 显式租户收敛（异步线程无请求上下文）
     * @throws IllegalStateException state 不存在、租户不符或 status ∉ {PENDING_APPROVAL, VECTORIZING}
     */
    PipelineStatus resumeVectorize(UUID taskId, Long tenantId);

    /**
     * 投递后置段：注册到当前事务的 afterCommit，提交后才真正入队管道线程池。
     * 无事务上下文时直接投递（兜底，便于测试与非事务调用方）。
     *
     * @throws java.util.concurrent.RejectedExecutionException afterCommit 阶段线程池队列满时向上抛（不得吞，见 §4.5）
     */
    void submitVectorize(UUID taskId, Long tenantId);

    /**
     * 重新送审前复位管道状态：终态（SUCCESS/FAILED）→ PENDING_APPROVAL，非终态与缺失记录不动。
     *
     * <p>下架后重新送审时，管道 state 仍是上一轮的 SUCCESS。若不复位，审批通过后
     * {@link #resumeVectorize} 会因准入判据不含 SUCCESS 而必然拒绝，发布态永久卡在 PUBLISHING
     * 且无出口（审批单已 APPROVED，续跑重试只收 PENDING 单）。</p>
     */
    void prepareForResubmit(UUID taskId, Long tenantId);

    /** 按 documentId 找最新管道任务 ID（送审入口需要 taskId 才能续跑后置段）；无记录返回 null。 */
    UUID findTaskIdByDocumentId(Long documentId, Long tenantId);
}