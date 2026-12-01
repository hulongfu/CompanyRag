package com.company.rag.common.security;

import io.jsonwebtoken.*;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.util.Collections;
import java.util.Date;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtTokenProvider {

    private final JwtProperties jwtProperties;

    /**
     * 生成 Access Token（携带 userId、username、tenantIds、role）
     */
    /** 生成 Access Token（自动分配 jti）。 */
    public String generateAccessToken(Long userId, String username, List<Long> tenantIds, String role) {
        return generateAccessToken(userId, username, tenantIds, role, java.util.UUID.randomUUID().toString());
    }

    /**
     * 生成带指定 jti 的 Access Token。
     *
     * <p>与同一会话的 refresh token 共用 jti：登出时从 access token 解析 jti 即可吊销白名单，
     * 无需前端额外传 refreshToken。刷新时两个 token 一起换新 jti。</p>
     */
    public String generateAccessToken(Long userId, String username, List<Long> tenantIds, String role, String jti) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + jwtProperties.getAccessTokenExpiration());

        return Jwts.builder()
                .subject(String.valueOf(userId))
                // type=access：与 refresh token 区分用途，防止长效 refresh token 冒充 access token 访问业务 API
                .claim("type", "access")
                .claim("username", username)
                .claim("tenantIds", tenantIds != null ? tenantIds : Collections.emptyList())
                .claim("role", role)
                .claim("jti", jti)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(getSigningKey())
                .compact();
    }

    /**
     * 生成 Refresh Token（自动分配 jti）。
     *
     * <p>jti 是服务端白名单的键：每次刷新原子删旧写新，旧 token 再用返回 401。
     * 没有 jti 就无法区分「本次登录」与「上一次登录」，轮换形同虚设。</p>
     */
    public String generateRefreshToken(Long userId) {
        return generateRefreshToken(userId, java.util.UUID.randomUUID().toString());
    }

    /** 生成带指定 jti 的 Refresh Token（登录签发新会话 / 刷新轮换时传新 jti）。 */
    public String generateRefreshToken(Long userId, String jti) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + jwtProperties.getRefreshTokenExpiration());

        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("type", "refresh")
                // jti：服务端白名单键，参与签名不可伪造；缺 jti 的旧 token 一律 fail-closed
                .claim("jti", jti)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(getSigningKey())
                .compact();
    }

    /**
     * 从 Token 取 jti；缺声明/签名无效返回 null（fail-closed）。
     * Access 与 Refresh 都带 jti，登出时从 access token 取它吊销对应白名单。
     */
    public String getJtiFromToken(String token) {
        try {
            return parseToken(token).get("jti", String.class);
        } catch (JwtException | IllegalArgumentException e) {
            log.warn("JWT jti 解析失败：{}", e.getMessage());
            return null;
        }
    }

    public Long getUserIdFromToken(String token) {
        Claims claims = parseToken(token);
        return Long.valueOf(claims.getSubject());
    }

    /**
     * 从 Token 中获取用户名
     */
    public String getUsernameFromToken(String token) {
        Claims claims = parseToken(token);
        return claims.get("username", String.class);
    }

    /**
     * 从 Token 中获取可访问的租户 ID 列表
     */
    @SuppressWarnings("unchecked")
    public List<Long> getTenantIdsFromToken(String token) {
        Claims claims = parseToken(token);
        Object obj = claims.get("tenantIds");
        if (obj instanceof List) {
            List<?> rawList = (List<?>) obj;
            return rawList.stream()
                    .map(v -> v instanceof Number ? ((Number) v).longValue() : Long.valueOf(v.toString()))
                    .toList();
        }
        return Collections.emptyList();
    }

    /**
     * @deprecated 新架构不再使用，保留用于向后兼容
     */
    @Deprecated
    public Long getTenantIdFromToken(String token) {
        Claims claims = parseToken(token);
        return claims.get("tenantId", Long.class);
    }

    public String getRoleFromToken(String token) {
        Claims claims = parseToken(token);
        return claims.get("role", String.class);
    }

    public boolean validateToken(String token) {
        try {
            parseToken(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            log.warn("JWT 校验失败：{}", e.getMessage());
            return false;
        }
    }

    /**
     * 校验 Token 有效且类型为 access。
     * 业务 API 认证入口必须用本方法：仅验签名会让 7 天有效期的 refresh token 冒充 access token。
     */
    public boolean validateAccessToken(String token) {
        return "access".equals(getTokenType(token));
    }

    /**
     * 校验 Token 有效且类型为 refresh。/api/auth/refresh 必须用本方法，
     * 防止 access token 反向换取新凭证。
     */
    public boolean validateRefreshToken(String token) {
        return "refresh".equals(getTokenType(token));
    }

    /**
     * 获取 Token 的 type 声明；签名无效/过期/缺 type 时返回 null（fail-closed）。
     */
    public String getTokenType(String token) {
        try {
            return parseToken(token).get("type", String.class);
        } catch (JwtException | IllegalArgumentException e) {
            log.warn("JWT 类型解析失败：{}", e.getMessage());
            return null;
        }
    }

    private Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(getSigningKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    private SecretKey getSigningKey() {
        byte[] keyBytes = Decoders.BASE64.decode(jwtProperties.getSecret());
        return Keys.hmacShaKeyFor(keyBytes);
    }
}
