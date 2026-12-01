package com.company.rag.document.pipeline;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 文档列表分页视图。
 *
 * <p>项目未注册 MyBatis-Plus 的 PaginationInnerInterceptor（见 TenantMyBatisPlusConfig），
 * 分页由 Service 手写 LIMIT/OFFSET + 独立 count 完成，本 VO 承担结果封装。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DocumentPageVO {

    /** 当前页的状态视图；装配口径与 listStatuses 完全一致。 */
    private List<DocumentStatusVO> records;

    /** 满足筛选条件的总数（不含 LIMIT/OFFSET），供前端分页控件使用。 */
    private long total;

    /** 当前页码，从 1 开始。 */
    private int page;

    /** 每页条数，服务端上限 200，防滥用。 */
    private int size;
}
