package com.company.rag.web.controller;

import com.company.rag.common.exception.BizException;
import com.company.rag.common.model.R;
import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.document.service.DocumentParseService;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 下架端点单元测试：租户上下文透传、缺省租户兜底、Service 异常透传。
 * 权限边界（hasRole('ADMIN')）由 @PreAuthorize 声明式保证，不在直调单测覆盖范围内。
 */
@ExtendWith(MockitoExtension.class)
class DocumentControllerUnpublishTest {

    @Mock
    private DocumentParseService documentParseService;
    @Mock
    private DocumentPipelineService documentPipelineService;

    @InjectMocks
    private DocumentController controller;

    @AfterEach
    void clearTenant() {
        TenantContext.setTenantId(null);
    }

    @Test
    void unpublishShouldPassTenantContextToService() {
        TenantContext.setTenantId(7L);

        R<Void> r = controller.unpublish(100L, "内容过时");

        assertThat(r.getCode()).isEqualTo(200);
        verify(documentParseService).unpublishDocument(100L, 7L, "内容过时");
    }

    @Test
    void unpublishShouldFallbackToDefaultTenantWhenContextMissing() {
        // 与既有 delete 端点同款兜底约定（开发环境无拦截器上下文）
        R<Void> r = controller.unpublish(100L, "误上架");

        assertThat(r.getCode()).isEqualTo(200);
        verify(documentParseService).unpublishDocument(100L, 1L, "误上架");
    }

    @Test
    void unpublishShouldPropagateServiceBizException() {
        doThrow(new BizException(400, "下架理由不能为空"))
                .when(documentParseService).unpublishDocument(anyLong(), anyLong(), anyString());

        assertThatThrownBy(() -> controller.unpublish(100L, " "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("下架理由不能为空");
    }

    @Test
    void unpublishShouldNotTouchDeletePath() {
        // 下架与删除是两条独立链路：下架绝不允许顺带删除文档记录
        controller.unpublish(100L, "临时撤下");

        verify(documentParseService, never()).deleteDocument(anyLong(), anyLong());
    }
}
