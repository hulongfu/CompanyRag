package com.company.rag.common.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JwtTokenProviderTest {

    private JwtTokenProvider tokenProvider;

    @BeforeEach
    void setUp() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("dGVzdC1zZWNyZXQta2V5LWZvci1qd3QtdG9rZW4tZ2VuZXJhdGlvbi0xMjM0NTY=");
        properties.setAccessTokenExpiration(3600000L);
        properties.setRefreshTokenExpiration(86400000L);
        tokenProvider = new JwtTokenProvider(properties);
    }

    @Test
    void generateAccessToken_shouldReturnValidToken() {
        String token = tokenProvider.generateAccessToken(1L, "test-user", java.util.List.of(1L, 2L), "admin");
        assertNotNull(token);
        assertTrue(tokenProvider.validateToken(token));
        assertEquals(1L, tokenProvider.getUserIdFromToken(token));
        assertEquals("admin", tokenProvider.getRoleFromToken(token));
    }

    @Test
    void generateRefreshToken_shouldReturnValidToken() {
        String token = tokenProvider.generateRefreshToken(1L);
        assertNotNull(token);
        assertTrue(tokenProvider.validateToken(token));
        assertEquals(1L, tokenProvider.getUserIdFromToken(token));
    }

    @Test
    void validateToken_withInvalidToken_shouldReturnFalse() {
        assertFalse(tokenProvider.validateToken("invalid-token"));
    }

    @Test
    void validateToken_withExpiredToken_shouldReturnFalse() throws Exception {
        JwtProperties shortExp = new JwtProperties();
        shortExp.setSecret("dGVzdC1zZWNyZXQta2V5LWZvci1qd3QtdG9rZW4tZ2VuZXJhdGlvbi0xMjM0NTY=");
        shortExp.setAccessTokenExpiration(1L);
        JwtTokenProvider shortProvider = new JwtTokenProvider(shortExp);

        String token = shortProvider.generateAccessToken(1L, "test-user", java.util.List.of(1L), "admin");
        Thread.sleep(10);
        assertFalse(shortProvider.validateToken(token));
    }

    @Test
    void validateAccessToken_withRefreshToken_shouldReturnFalse() {
        // 越权场景：refresh token 不得通过 access token 校验
        String refreshToken = tokenProvider.generateRefreshToken(1L);
        assertTrue(tokenProvider.validateToken(refreshToken));
        assertFalse(tokenProvider.validateAccessToken(refreshToken));
    }

    @Test
    void validateRefreshToken_withAccessToken_shouldReturnFalse() {
        // 反向场景：access token 不得用于刷新
        String accessToken = tokenProvider.generateAccessToken(1L, "test-user", java.util.List.of(1L), "admin");
        assertTrue(tokenProvider.validateToken(accessToken));
        assertFalse(tokenProvider.validateRefreshToken(accessToken));
    }

    @Test
    void validateAccessToken_withGarbageToken_shouldReturnFalse() {
        assertFalse(tokenProvider.validateAccessToken("not-a-jwt"));
        assertFalse(tokenProvider.validateRefreshToken(""));
        assertNull(tokenProvider.getTokenType("garbage"));
    }

    // ---- refreshToken 状态化：jti 唯一性与提取 ----

    @Test
    void generateRefreshToken_shouldCarryUniqueJti() {
        // 同用户同一秒连续签发必须不同（原实现只有 sub/type/iat/exp，同秒字节相同）
        String a = tokenProvider.generateRefreshToken(1L, "jti-a");
        String b = tokenProvider.generateRefreshToken(1L, "jti-b");
        assertNotEquals(a, b, "jti 不同则整个 token 必须不同");
        assertEquals("jti-a", tokenProvider.getJtiFromToken(a));
        assertEquals("jti-b", tokenProvider.getJtiFromToken(b));
        assertTrue(tokenProvider.validateRefreshToken(a));
    }

    @Test
    void getJtiFromToken_withoutJti_shouldReturnNull() {
        // 修复前签发的旧 refresh token（只有 sub/type/iat/exp，无 jti）：
        // 必须 fail-closed 返回 null，让它走「无白名单键 → 401 重新登录」而不是被当成有效会话
        io.jsonwebtoken.JwtBuilder legacyBuilder = io.jsonwebtoken.Jwts.builder()
                .subject("1")
                .claim("type", "refresh")
                .issuedAt(new java.util.Date())
                .expiration(new java.util.Date(System.currentTimeMillis() + 60000));
        JwtProperties p = new JwtProperties();
        p.setSecret("dGVzdC1zZWNyZXQta2V5LWZvci1qd3QtdG9rZW4tZ2VuZXJhdGlvbi0xMjM0NTY=");
        String legacy = legacyBuilder.signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                io.jsonwebtoken.io.Decoders.BASE64.decode(p.getSecret()))).compact();

        assertTrue(tokenProvider.validateRefreshToken(legacy));
        assertNull(tokenProvider.getJtiFromToken(legacy));
    }

    @Test
    void generateRefreshToken_withoutExplicitJti_shouldStillGenerateUniqueJti() {
        // 保留的原方法不能退回「无 jti」；否则登录路径一不小心就会签发不可追踪凭证
        String a = tokenProvider.generateRefreshToken(1L);
        String b = tokenProvider.generateRefreshToken(1L);
        assertNotNull(tokenProvider.getJtiFromToken(a));
        assertNotNull(tokenProvider.getJtiFromToken(b));
        assertNotEquals(tokenProvider.getJtiFromToken(a), tokenProvider.getJtiFromToken(b));
    }

    @Test
    void generateAccessToken_shouldCarryJtiForLogoutRevocation() {
        String token = tokenProvider.generateAccessToken(1L, "u", java.util.List.of(1L), "user", "jti-x");
        assertEquals("jti-x", tokenProvider.getJtiFromToken(token));
        assertTrue(tokenProvider.validateAccessToken(token));
    }
}
