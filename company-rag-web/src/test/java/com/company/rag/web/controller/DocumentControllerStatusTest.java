package com.company.rag.web.controller;

import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.document.pipeline.DocumentStatusVO;
import com.company.rag.document.pipeline.PipelineStatusVO;
import com.company.rag.document.service.DocumentParseService;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 文档状态端点单测：租户透传、fail-closed、错误详情按角色脱敏（两端点统一）。
 */
@ExtendWith(MockitoExtension.class)
class DocumentControllerStatusTest {

    private static final String LONG_ERROR = "org.apache.tika.exception.TikaException: /secret/internal/path ".repeat(4);

    @Mock
    private DocumentParseService documentParseService;
    @Mock
    private DocumentPipelineService documentPipelineService;
    @InjectMocks
    private DocumentController controller;

    @BeforeEach
    void setUp() {
        // 每个用例都带租户；用例 2 显式清空覆盖
        TenantContext.setTenantId(7L);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(null);
        SecurityContextHolder.clearContext();
    }

    private void authenticate(String role) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("u", "pw",
                        List.of(new SimpleGrantedAuthority("ROLE_" + role.toUpperCase()))));
    }

    @Test
    void listShouldDelegateToPipelineServiceWithTenant() {
        DocumentStatusVO vo = new DocumentStatusVO();
        vo.setId(1L);
        vo.setErrorMsg(LONG_ERROR);
        when(documentPipelineService.listStatuses(7L)).thenReturn(List.of(vo));

        var result = controller.list();

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).hasSize(1);
        verify(documentPipelineService).listStatuses(7L);
    }

    @Test
    void listShouldRejectWhenTenantMissing() {
        TenantContext.setTenantId(null);

        assertThatThrownBy(() -> controller.list())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("租户 ID 不能为空");
        verify(documentPipelineService, never()).listStatuses(any());
    }

    @Test
    void viewerShouldNotReceiveErrorMsgFromList() {
        authenticate("VIEWER");
        DocumentStatusVO vo = new DocumentStatusVO();
        vo.setErrorMsg(LONG_ERROR);
        vo.setErrorStep("VECTORIZE");
        when(documentPipelineService.listStatuses(7L)).thenReturn(List.of(vo));

        DocumentStatusVO returned = controller.list().getData().get(0);

        assertThat(returned.getErrorMsg()).isNull();
        assertThat(returned.getErrorStep()).isEqualTo("VECTORIZE");
    }

    @Test
    void viewerShouldNotReceiveErrorMsgFromStatus() {
        authenticate("VIEWER");
        UUID taskId = UUID.randomUUID();
        PipelineStatusVO vo = new PipelineStatusVO();
        vo.setErrorMsg(LONG_ERROR);
        vo.setErrorStep("VECTORIZE");
        when(documentPipelineService.getStatus(taskId, 7L)).thenReturn(vo);

        PipelineStatusVO returned = controller.status(taskId).getData();

        assertThat(returned.getErrorMsg()).isNull();
        assertThat(returned.getErrorStep()).isEqualTo("VECTORIZE");
    }

    @Test
    void adminShouldReceiveTruncatedErrorMsg() {
        authenticate("ADMIN");
        DocumentStatusVO vo = new DocumentStatusVO();
        vo.setErrorMsg(LONG_ERROR);
        when(documentPipelineService.listStatuses(7L)).thenReturn(List.of(vo));
        assertThat(LONG_ERROR.length()).isGreaterThan(120);

        String returned = controller.list().getData().get(0).getErrorMsg();

        assertThat(returned).hasSize(120);
        assertThat(returned).endsWith("…");
    }
}
