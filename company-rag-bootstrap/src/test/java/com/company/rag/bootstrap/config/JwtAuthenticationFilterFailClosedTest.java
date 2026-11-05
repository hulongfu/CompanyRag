package com.company.rag.bootstrap.config;

import com.company.rag.common.security.JwtTokenProvider;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.model.Tenant;
import com.company.rag.tenant.service.TenantService;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * JwtAuthenticationFilter 的租户上下文建立与 fail-closed 行为测试。
 * <p>核心断言：缺少/非法 X-Tenant-Id 时绝不回落到 token 里的第一个租户。</p>
 */
class JwtAuthenticationFilterFailClosedTest {

    private JwtTokenProvider jwtTokenProvider;
    private TenantService tenantService;
    private JwtAuthenticationFilter filter;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;

    @BeforeEach
    void setUp() {
        jwtTokenProvider = mock(JwtTokenProvider.class);
        tenantService = mock(TenantService.class);
        filter = new JwtAuthenticationFilter(jwtTokenProvider, tenantService);
        request = new MockHttpServletRequest("GET", "/api/document/list");
        response = new MockHttpServletResponse();
        TenantContext.clear();
        SecurityContextHolder.clearContext();

        when(jwtTokenProvider.validateAccessToken("token")).thenReturn(true);
        when(jwtTokenProvider.getUserIdFromToken("token")).thenReturn(100L);
        when(jwtTokenProvider.getUsernameFromToken("token")).thenReturn("tester");
        when(jwtTokenProvider.getRoleFromToken("token")).thenReturn("admin");
        when(jwtTokenProvider.getTenantIdsFromToken("token")).thenReturn(List.of(7L, 8L));
        request.addHeader("Authorization", "Bearer token");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    private Tenant tenant(long id, String schema) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setSchemaName(schema);
        return tenant;
    }

    @Test
    void validTenantHeader_EstablishesTenantContext() throws ServletException, IOException {
        request.addHeader("X-Tenant-Id", "7");
        when(tenantService.getById(7L)).thenReturn(tenant(7L, "tenant_007"));

        // TenantContext 由 Filter 在 doFilter 期间持有、finally 清理，故在链内断言
        final Long[] seenTenantId = new Long[1];
        final String[] seenSchema = new String[1];
        filter.doFilter(request, response, (req, res) -> {
            seenTenantId[0] = TenantContext.getTenantId();
            seenSchema[0] = TenantContext.getSchema();
        });

        assertEquals(7L, seenTenantId[0]);
        assertEquals("tenant_007", seenSchema[0]);
    }

    @Test
    void missingTenantHeader_DoesNotFallBackToFirstTenant() throws ServletException, IOException {
        final Long[] seenTenantId = new Long[1];
        filter.doFilter(request, response, (req, res) -> seenTenantId[0] = TenantContext.getTenantId());

        // fail-closed：不得静默落到 tenantIds.get(0)=7
        assertNull(seenTenantId[0]);
        // 认证仍然有效，平台级接口可继续访问
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        SecurityUser user = (SecurityUser) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        assertEquals(100L, user.getUserId());
        assertNull(user.getTenantId());
    }

    @Test
    void malformedTenantHeader_DoesNotFallBackToFirstTenant() throws ServletException, IOException {
        request.addHeader("X-Tenant-Id", "abc");

        final Long[] seenTenantId = new Long[1];
        filter.doFilter(request, response, (req, res) -> seenTenantId[0] = TenantContext.getTenantId());

        assertNull(seenTenantId[0]);
    }

    @Test
    void tenantNotInToken_ClearsAuthenticationButKeepsChainAnonymous() throws ServletException, IOException {
        request.addHeader("X-Tenant-Id", "999");

        final boolean[] chainInvokedWithAuth = new boolean[]{true};
        filter.doFilter(request, response, (req, res) ->
                chainInvokedWithAuth[0] = SecurityContextHolder.getContext().getAuthentication() != null);

        assertEquals(false, chainInvokedWithAuth[0]);
    }

    @Test
    void anonymousRequest_LeavesContextEmpty() throws ServletException, IOException {
        request.removeHeader("Authorization");

        final boolean[] chainInvoked = new boolean[]{false};
        filter.doFilter(request, response, (req, res) -> {
            chainInvoked[0] = true;
            assertNull(TenantContext.getTenantId());
        });

        assertEquals(true, chainInvoked[0]);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void contextIsClearedAfterRequestCompletes() throws ServletException, IOException {
        request.addHeader("X-Tenant-Id", "7");
        when(tenantService.getById(7L)).thenReturn(tenant(7L, "tenant_007"));

        filter.doFilter(request, response, new MockFilterChain());

        assertNull(TenantContext.getTenantId());
        assertNull(TenantContext.getSchema());
    }
}
