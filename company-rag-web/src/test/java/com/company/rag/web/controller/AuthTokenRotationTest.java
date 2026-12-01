package com.company.rag.web.controller;

import com.company.rag.common.model.R;
import com.company.rag.common.security.JwtProperties;
import com.company.rag.common.security.JwtTokenProvider;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.service.TenantService;
import com.company.rag.web.model.AuthRequest;
import com.company.rag.web.model.AuthResponse;
import com.company.rag.web.security.RefreshTokenStore;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * refreshToken 真轮换的行为测试（纯 Mockito）。
 *
 * <p>锁死三件事：登录登记白名单、刷新必须原子轮换且旧 jti 复用失败、登出吊销。
 * 原实现「签发新字符串但不作废旧 token」在这里必然变红。</p>
 */
class AuthTokenRotationTest {

    private AuthenticationManager authenticationManager;
    private JwtTokenProvider jwtTokenProvider;
    private JwtProperties jwtProperties;
    private TenantService tenantService;
    private AuditLogService auditLogService;
    private RefreshTokenStore store;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        authenticationManager = mock(AuthenticationManager.class);
        jwtTokenProvider = mock(JwtTokenProvider.class);
        jwtProperties = mock(JwtProperties.class);
        tenantService = mock(TenantService.class);
        auditLogService = mock(AuditLogService.class);
        store = mock(RefreshTokenStore.class);
        controller = new AuthController(authenticationManager, jwtTokenProvider, jwtProperties,
                tenantService, auditLogService, store);
        SecurityContextHolder.clearContext();
        when(jwtProperties.getRefreshTokenExpiration()).thenReturn(604800000L);
        when(jwtProperties.getAccessTokenExpiration()).thenReturn(7200000L);
    }

    private void stubLoginUser() {
        SecurityUser su = new SecurityUser(7L, 3L, List.of(3L), "alice", "pw", "user", true);
        Authentication auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(su);
        when(authenticationManager.authenticate(any())).thenReturn(auth);
    }

    @Test
    void login_shouldRegisterJtiInWhitelist() {
        stubLoginUser();
        when(jwtTokenProvider.generateAccessToken(any(), any(), any(), any(), any())).thenReturn("access-new");
        when(jwtTokenProvider.generateRefreshToken(eq(7L), anyString())).thenReturn("refresh-with-jti");

        AuthRequest req = new AuthRequest();
        req.setUsername("alice");
        req.setPassword("pw");
        R<AuthResponse> result = controller.login(req);

        assertEquals(200, result.getCode());
        verify(store).register(anyString(), eq(7L), eq(604800000L));
    }

    @Test
    void refresh_shouldRotateAtomicallyAndReturnNewTokens() {
        when(jwtTokenProvider.validateRefreshToken("old-refresh")).thenReturn(true);
        when(jwtTokenProvider.getJtiFromToken("old-refresh")).thenReturn("jti-old");
        when(jwtTokenProvider.getUserIdFromToken("old-refresh")).thenReturn(7L);
        when(jwtTokenProvider.generateRefreshToken(eq(7L), anyString())).thenReturn("refresh-new");
        when(jwtTokenProvider.generateAccessToken(eq(7L), any(), any(), any(), anyString())).thenReturn("access-new");
        when(store.rotate(eq("jti-old"), anyString(), eq(7L), eq(604800000L))).thenReturn(true);
        SecurityUser su = new SecurityUser(7L, 3L, List.of(3L), "alice", "pw", "user", true);
        when(tenantService.loadSecurityUserById(7L)).thenReturn(su);

        AuthController.RefreshTokenRequest req = new AuthController.RefreshTokenRequest();
        req.setRefreshToken("old-refresh");
        R<AuthResponse> result = controller.refreshToken(req);

        assertEquals(200, result.getCode());
        assertEquals("access-new", result.getData().getToken());
        assertEquals("refresh-new", result.getData().getRefreshToken());
        verify(store).rotate(eq("jti-old"), anyString(), eq(7L), eq(604800000L));
        // 新 jti 必须写进两个新 token（不是复用旧 jti）
        verify(jwtTokenProvider).generateRefreshToken(eq(7L), argThat(jti -> !"jti-old".equals(jti)));
        verify(jwtTokenProvider).generateAccessToken(eq(7L), any(), any(), any(), argThat(jti -> !"jti-old".equals(jti)));
    }

    @Test
    void refresh_shouldRejectReplayedOldToken() {
        when(jwtTokenProvider.validateRefreshToken("replayed")).thenReturn(true);
        when(jwtTokenProvider.getJtiFromToken("replayed")).thenReturn("jti-consumed");
        when(jwtTokenProvider.getUserIdFromToken("replayed")).thenReturn(7L);
        when(store.rotate(eq("jti-consumed"), anyString(), eq(7L), anyLong())).thenReturn(false);

        AuthController.RefreshTokenRequest req = new AuthController.RefreshTokenRequest();
        req.setRefreshToken("replayed");
        R<AuthResponse> result = controller.refreshToken(req);

        assertEquals(401, result.getCode(), "旧 jti 再用必须 401");
        verify(jwtTokenProvider, never()).generateAccessToken(any(), any(), any(), any(), any());
        verify(jwtTokenProvider, never()).generateRefreshToken(anyLong(), anyString());
    }

    @Test
    void refresh_shouldRejectTokenWithoutJti() {
        when(jwtTokenProvider.validateRefreshToken("legacy")).thenReturn(true);
        when(jwtTokenProvider.getJtiFromToken("legacy")).thenReturn(null);

        AuthController.RefreshTokenRequest req = new AuthController.RefreshTokenRequest();
        req.setRefreshToken("legacy");
        R<AuthResponse> result = controller.refreshToken(req);

        assertEquals(401, result.getCode(), "修复前的无 jti token 必须 fail-closed");
        verify(store, never()).rotate(anyString(), anyString(), anyLong(), anyLong());
    }

    @Test
    void refresh_shouldRejectAccessTokenReverseExchange() {
        when(jwtTokenProvider.validateRefreshToken("an-access-token")).thenReturn(false);

        AuthController.RefreshTokenRequest req = new AuthController.RefreshTokenRequest();
        req.setRefreshToken("an-access-token");
        assertEquals(401, controller.refreshToken(req).getCode());
        verify(store, never()).rotate(anyString(), anyString(), anyLong(), anyLong());
    }

    @Test
    void logout_shouldRevokeJtiFromAccessToken() {
        SecurityUser su = new SecurityUser(7L, 3L, List.of(3L), "alice", "pw", "user", true);
        Authentication auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(su);
        SecurityContextHolder.getContext().setAuthentication(auth);

        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer access-with-jti");
        when(jwtTokenProvider.getJtiFromToken("access-with-jti")).thenReturn("jti-current");

        R<Void> result = controller.logout(request);

        assertEquals(200, result.getCode());
        verify(store).revoke("jti-current", 7L);
    }
}
