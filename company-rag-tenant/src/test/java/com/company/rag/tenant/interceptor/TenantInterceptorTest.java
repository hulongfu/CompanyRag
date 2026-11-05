package com.company.rag.tenant.interceptor;

import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TenantInterceptor 租户上下文来源与 fail-closed 行为测试。
 * <p>覆盖：已认证请求以 JWT 为唯一事实来源、未声明租户时不回落、未认证请求仍走请求头通道。</p>
 */
class TenantInterceptorTest {

    private TenantMapper tenantMapper;
    private TenantInterceptor interceptor;
    private HttpServletRequest request;
    private HttpServletResponse response;

    @BeforeEach
    void setUp() {
        tenantMapper = mock(TenantMapper.class);
        interceptor = new TenantInterceptor(null, tenantMapper);
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    private void authenticate(Long userId, Long currentTenantId, List<Long> tenantIds) {
        SecurityUser user = new SecurityUser(userId, currentTenantId, tenantIds, "tester", "", "admin", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }

    @Test
    void preHandle_UsesJwtTenantAndIgnoresUnverifiedHeader() {
        // JWT 已认证到租户 7，但请求头伪造为 999：必须以 JWT 结论为准
        authenticate(100L, 7L, List.of(7L));
        Tenant tenant = new Tenant();
        tenant.setId(7L);
        tenant.setSchemaName("tenant_007");
        when(tenantMapper.selectById(7L)).thenReturn(tenant);
        ((MockHttpServletRequest) request).addHeader("X-Tenant-Id", "999");

        assertTrue(interceptor.preHandle(request, response, new Object()));

        assertEquals(7L, TenantContext.getTenantId());
        assertEquals("tenant_007", TenantContext.getSchema());
        assertEquals(100L, TenantContext.getUserId());
        verify(tenantMapper, never()).selectById(999L);
    }

    @Test
    void preHandle_AuthenticatedWithoutTenant_LeavesContextEmptyAndSkipsLookup() {
        // 未声明 X-Tenant-Id 的平台级调用：不得回落成任何租户，也不得查库
        authenticate(100L, null, List.of(7L, 8L));

        assertTrue(interceptor.preHandle(request, response, new Object()));

        assertNull(TenantContext.getTenantId());
        assertNull(TenantContext.getSchema());
        assertEquals(100L, TenantContext.getUserId());
        verify(tenantMapper, never()).selectById(any());
    }

    @Test
    void preHandle_AuthenticatedWithUnknownTenant_DoesNotSetSchema() {
        authenticate(100L, 7L, List.of(7L));
        when(tenantMapper.selectById(7L)).thenReturn(null);

        assertTrue(interceptor.preHandle(request, response, new Object()));

        assertEquals(7L, TenantContext.getTenantId());
        assertNull(TenantContext.getSchema());
    }

    @Test
    void preHandle_Unauthenticated_FallsBackToHeaderChannel() {
        // 无 SecurityContext（如 MCP 自管通道）：仍按既有行为从请求头建立上下文
        Tenant tenant = new Tenant();
        tenant.setId(3L);
        tenant.setSchemaName("tenant_003");
        when(tenantMapper.selectById(3L)).thenReturn(tenant);
        MockHttpServletRequest mockRequest = (MockHttpServletRequest) request;
        mockRequest.addHeader("X-Tenant-Id", "3");
        mockRequest.addHeader("X-User-Id", "55");

        assertTrue(interceptor.preHandle(request, response, new Object()));

        assertEquals(3L, TenantContext.getTenantId());
        assertEquals("tenant_003", TenantContext.getSchema());
        assertEquals(55L, TenantContext.getUserId());
    }

    @Test
    void preHandle_UnauthenticatedWithMalformedHeader_LeavesContextEmpty() {
        ((MockHttpServletRequest) request).addHeader("X-Tenant-Id", "not-a-number");

        assertTrue(interceptor.preHandle(request, response, new Object()));

        assertNull(TenantContext.getTenantId());
        assertNull(TenantContext.getSchema());
    }
}
