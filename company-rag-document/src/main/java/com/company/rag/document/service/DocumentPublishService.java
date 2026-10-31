package com.company.rag.document.service;

import com.company.rag.common.exception.BizException;
import com.company.rag.document.entity.Document;

/**
 * 文档发布状态服务：{@code rag_document.publish_status} 的<b>唯一写入口</b>（设计 §2.2 字段所有权）。
 *
 * <p>与 {@code rag_document.status}（ETL 处理进度：0/1/2/-1）解耦。发布态是延迟向量化闭环的
 * <b>唯一权威状态源</b>：删除保护、前端展示、补偿对账一律只读它，不得掺 status 推断。</p>
 *
 * <p>配套的框架层护栏：{@code Document.publishStatus} 上标了
 * {@code @TableField(updateStrategy = NEVER)}，故 updateById(整实体) 无法写该列，
 * 写路径被压缩到本实现的 UpdateWrapper.set 一处。</p>
 */
public interface DocumentPublishService {

    /** 未进入发布流程（默认值） */
    String NONE = "NONE";
    /** 已提交，等待人工审批（工作流在审批门前挂起期间的状态） */
    String PENDING_APPROVAL = "PENDING_APPROVAL";
    /** 审批通过，后置向量化执行中（检索尚不可见） */
    String PUBLISHING = "PUBLISHING";
    /** 已上架，检索可见 */
    String PUBLISHED = "PUBLISHED";
    /** 审批拒绝 */
    String REJECTED = "REJECTED";
    /** 审批超时（禁删，但可补送审） */
    String EXPIRED = "EXPIRED";

    /**
     * 校验文档可送审（设计 §4.7）：存在 + 属于本租户 + publish_status ∈ {NONE, REJECTED, EXPIRED}
     * + doc_chunk 有行。<b>不再校验 status == 2</b>（延迟向量化后待审文档 status 恒为 1，
     * 沿用旧校验会让补送审 100% 抛异常）。
     *
     * @param documentId 文档 ID
     * @param tenantId   租户 ID（显式收敛，防越权读取他租户文档）
     * @return 文档实体
     * @throws BizException 文档不存在 / 越权 / 发布态不可送审 / chunk 未就绪
     */
    Document requirePublishable(Long documentId, Long tenantId);

    /**
     * 送审入口幂等判定（§4.7）：仅 PUBLISHING / PUBLISHED 返回 true（应幂等返回当前状态，不报错）。
     *
     * <p><b>为什么 PENDING_APPROVAL 不算幂等命中</b>：审批模式下前置段末端会先
     * {@code markPendingApproval} 再发 {@code DocumentChunkReadyEvent}，自动送审与手动补送看到的
     * 第一个状态必然是 PENDING_APPROVAL。若据此判幂等，{@code instanceService.start} 永远不会执行，
     * 文档将永久停在「待审批但无审批单」的死档态。故幂等判据只能是<b>在途审批单是否存在</b>
     * （见 {@code DocPublishSubmitGuard}），发布态只用于排除「已在生效中 / 已上架」两种真重复。</p>
     */
    boolean isInFlightOrPublished(Long documentId, Long tenantId);

    /** 读当前发布态（权威源）；文档不存在或租户不符返回 null。 */
    String currentPublishStatus(Long documentId, Long tenantId);

    /** 置为待审批（合法来源：NONE / REJECTED / EXPIRED → PENDING_APPROVAL，同态幂等放行） */
    void markPendingApproval(Long documentId, Long tenantId);

    /** 置为生效中（唯一来源：审批图的 applyResult 节点） */
    void markPublishing(Long documentId, Long tenantId);

    /** 置为已发布，并发布 DocumentEvent(UPDATED) 触发检索缓存失效 */
    void markPublished(Long documentId, Long tenantId);

    /** 置为已拒绝 */
    void markRejected(Long documentId, Long tenantId);

    /** 置为已过期（仅 PENDING_APPROVAL → EXPIRED） */
    void markExpired(Long documentId, Long tenantId);

    /**
     * 下架：置回未发布（仅 PUBLISHED → NONE，同态幂等放行）。
     *
     * <p>下架改变检索可见性，实现必须在真实迁移后发布 {@code DocumentEvent(UPDATED)}
     * 触发检索缓存失效——{@code transition} 的自动发事件只覆盖目标态 PUBLISHED，
     * 目标态 NONE 不发，漏发会导致下架后旧内容仍可被检索（静默正确性故障）。</p>
     */
    void markUnpublished(Long documentId, Long tenantId);

    /**
     * 崩溃对账入口（§4.6 R12）：仅当当前态为 PUBLISHING 时收敛为 PUBLISHED。
     *
     * <p>与 {@link #markPublished} 分离的目的：对账要求<b>幂等</b>（并发下 rows==0 视为成功，不抛 notFound），
     * 但仍必须走本服务以保证发出 {@code DocumentEvent(UPDATED)}（否则检索缓存不失效）。</p>
     *
     * @return true 表示本次真正完成修复；false 表示已被其他线程修好（幂等成功）
     */
    boolean reconcilePublished(Long documentId, Long tenantId);
}
