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
 * 下架端点单元测试：租户上下文透传、租户缺失 fail-closed 拒绝、Service 异常透传。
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
    void unpublishShouldRejectWhenTenantContextMissing() {
        // fail-closed：租户上下文缺失不得回落到 1 号租户，否则漏传 X-Tenant-Id 会静默下架他人文档
        assertThatThrownBy(() -> controller.unpublish(100L, "误上架"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("租户 ID 不能为空");
        verify(documentParseService, never()).unpublishDocument(anyLong(), anyLong(), anyString());
    }

    @Test
    void unpublishShouldPropagateServiceBizException() {
        TenantContext.setTenantId(7L);
        doThrow(new BizException(400, "下架理由不能为空"))
                .when(documentParseService).unpublishDocument(anyLong(), anyLong(), anyString());

        assertThatThrownBy(() -> controller.unpublish(100L, " "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("下架理由不能为空");
    }

    @Test
    void unpublishShouldNotTouchDeletePath() {
        // 下架与删除是两条独立链路：下架绝不允许顺带删除文档记录
        TenantContext.setTenantId(7L);
        controller.unpublish(100L, "临时撤下");

        verify(documentParseService, never()).deleteDocument(anyLong(), anyLong());
    }
}
