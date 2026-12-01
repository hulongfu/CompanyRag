package com.company.rag.web.controller;

import com.company.rag.common.model.AuditLogContext;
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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 认证控制器
 * 
 * 提供登录、刷新令牌、登出功能
 */
@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final JwtTokenProvider jwtTokenProvider;
    private final JwtProperties jwtProperties;
    private final TenantService tenantService;
    private final AuditLogService auditLogService;
    private final RefreshTokenStore refreshTokenStore;
    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    /**
     * 用户登录
     * 
     * @param request 登录请求（用户名、密码）
     * @return 认证响应（Access Token、Refresh Token、用户信息）
     */
    @PostMapping("/login")
    public R<AuthResponse> login(@RequestBody AuthRequest request) {
        log.info("用户登录：{}", request.getUsername());

        try {
            // 1. 认证用户名密码
            Authentication authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(
                            request.getUsername(),
                            request.getPassword()
                    )
            );

            // 2. 获取用户信息
            SecurityUser securityUser = (SecurityUser) authentication.getPrincipal();
            Long userId = securityUser.getUserId();
            List<Long> tenantIds = securityUser.getTenantIds();
            Long currentTenantId = tenantIds != null && !tenantIds.isEmpty() ? tenantIds.get(0) : null;
            String role = securityUser.getRole();

            // 3. 生成 Access Token 和 Refresh Token（同一会话共用一个 jti）
            // jti 进 Redis 白名单：刷新时原子删旧写新，旧 token 再用直接 401。
            String sessionJti = java.util.UUID.randomUUID().toString();
            String accessToken = jwtTokenProvider.generateAccessToken(
                    userId, securityUser.getUsername(), tenantIds, role, sessionJti);
            String refreshToken = jwtTokenProvider.generateRefreshToken(userId, sessionJti);
            refreshTokenStore.register(sessionJti, userId, jwtProperties.getRefreshTokenExpiration());

            // 4. 记录审计日志（同步，登录成功即留痕；归属从 SecurityUser 取，不依赖切面）
            auditLogService.record(AuditLogContext.builder()
                    .actionType("LOGIN")
                    .targetType("USER")
                    .targetId(String.valueOf(userId))
                    .detail("用户登录成功：" + securityUser.getUsername())
                    .userId(userId)
                    .tenantId(securityUser.getTenantId() != null ? String.valueOf(securityUser.getTenantId()) : null)
                    .ipAddress(resolveIp())
                    .build());

            log.info("用户登录成功：{}, userId={}, tenantIds={}, currentTenantId={}, role={}", 
                    request.getUsername(), userId, tenantIds, currentTenantId, role);

            // 5. 返回认证响应
            AuthResponse response = AuthResponse.builder()
                    .token(accessToken)
                    .refreshToken(refreshToken)
                    .expireIn(jwtProperties.getAccessTokenExpiration())
                    .userId(userId)
                    .tenantIds(tenantIds)
                    .currentTenantId(currentTenantId)
                    .role(role)
                    .displayName(securityUser.getUsername())
                    .build();

            return R.ok(response);

        } catch (Exception e) {
            // 登录失败不记审计：失败时尚无 SecurityUser，取不到 tenant_id，而
            // audit_log.tenant_id 为 NOT NULL，插 null 会违反约束导致记录丢失。
            // 登录失败行为可依据更通用的安全事件监控（如 fail2ban / 网关层）追溯。
            log.warn("用户登录失败：{}, 原因：{}", request.getUsername(), e.getMessage(), e);
            return R.fail(401, "用户名或密码错误");
        }
    }

    /**
     * 刷新令牌
     * 
     * @param request 刷新令牌请求
     * @return 新的 Access Token
     */
    @PostMapping("/refresh")
    public R<AuthResponse> refreshToken(@RequestBody RefreshTokenRequest request) {
        log.info("刷新令牌");

        try {
            String refreshToken = request.getRefreshToken();

            // 1. 验证 Refresh Token（必须 type=refresh，防止 access token 反向换取新凭证）
            if (!jwtTokenProvider.validateRefreshToken(refreshToken)) {
                log.warn("Refresh Token 无效");
                return R.fail(401, "Refresh Token 无效或已过期");
            }

            // 2. 取 jti 与 userId。无 jti 的旧 token（修复前签发）一律 fail-closed。
            String oldJti = jwtTokenProvider.getJtiFromToken(refreshToken);
            if (oldJti == null) {
                log.warn("Refresh Token 缺 jti，拒绝换取新凭证");
                return R.fail(401, "Refresh Token 无效或已过期");
            }
            Long userId = jwtTokenProvider.getUserIdFromToken(refreshToken);

            // 3. 原子轮换：校验旧 jti 归属 → 删旧 → 写新。旧 token 再用（重放）返回 false。
            //    只作用于当前会话，不吊销该用户其它会话，避免多 tab 误杀。
            String newJti = java.util.UUID.randomUUID().toString();
            if (!refreshTokenStore.rotate(oldJti, newJti, userId, jwtProperties.getRefreshTokenExpiration())) {
                log.warn("Refresh Token 已被使用或已失效：userId={}", userId);
                return R.fail(401, "Refresh Token 已被使用或已失效，请重新登录");
            }

            // 4. 加载用户信息
            SecurityUser securityUser = tenantService.loadSecurityUserById(userId);
            if (securityUser == null) {
                log.warn("用户不存在：{}", userId);
                return R.fail(404, "用户不存在");
            }

            // 5. 获取租户列表和当前租户
            List<Long> tenantIds = securityUser.getTenantIds();
            Long currentTenantId = tenantIds != null && !tenantIds.isEmpty() ? tenantIds.get(0) : null;

            // 6. 新 Access Token 与新 Refresh Token 共用 newJti，与刚写入的白名单一致
            String newAccessToken = jwtTokenProvider.generateAccessToken(
                    securityUser.getUserId(),
                    securityUser.getUsername(),
                    tenantIds,
                    securityUser.getRole(),
                    newJti
            );

            log.info("刷新令牌成功：userId={}", userId);

            // 7. 返回新的认证响应
            AuthResponse response = AuthResponse.builder()
                    .token(newAccessToken)
                    // 真轮换：旧 jti 已删，旧 token 再用返回 401；新 token 的 jti 已写白名单
                    .refreshToken(jwtTokenProvider.generateRefreshToken(securityUser.getUserId(), newJti))
                    .expireIn(jwtProperties.getAccessTokenExpiration())
                    .userId(securityUser.getUserId())
                    .tenantIds(tenantIds)
                    .currentTenantId(currentTenantId)
                    .role(securityUser.getRole())
                    .displayName(securityUser.getUsername())
                    .build();

            return R.ok(response);

        } catch (Exception e) {
            log.warn("刷新令牌失败：{}", e.getMessage());
            return R.fail(401, "刷新令牌失败：" + e.getMessage());
        }
    }

    /**
     * 用户登出
     * 
     * @param request HTTP 请求
     * @return 登出结果
     */
    @PostMapping("/logout")
    public R<Void> logout(HttpServletRequest request) {
        try {
            // 1. 获取当前认证信息
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            
            if (authentication != null && authentication.getPrincipal() instanceof SecurityUser) {
                SecurityUser securityUser = (SecurityUser) authentication.getPrincipal();
                Long userId = securityUser.getUserId();

                // 1a. 吊销当前会话的 refresh 白名单。从 Authorization 头的 access token 取 jti
                //     （与 refresh token 共用同一 jti），无需前端改请求体；缺 jti 则跳过，不影响登出。
                String bearer = request != null ? request.getHeader("Authorization") : null;
                if (bearer != null && bearer.startsWith("Bearer ")) {
                    String accessToken = bearer.substring(7);
                    String jti = jwtTokenProvider.getJtiFromToken(accessToken);
                    if (refreshTokenStore.revoke(jti, userId)) {
                        log.info("登出已吊销 refresh 白名单：userId={}", userId);
                    }
                }

                // 2. 记录审计日志（同步；归属从当前认证主体取）
                auditLogService.record(AuditLogContext.builder()
                        .actionType("LOGOUT")
                        .targetType("USER")
                        .targetId(String.valueOf(userId))
                        .detail("用户登出：" + securityUser.getUsername())
                        .userId(userId)
                        .tenantId(securityUser.getTenantId() != null ? String.valueOf(securityUser.getTenantId()) : null)
                        .ipAddress(resolveIp())
                        .build());

                log.info("用户登出：{}, userId={}", securityUser.getUsername(), userId);
            }

            // 3. 清除 SecurityContext
            SecurityContextHolder.clearContext();

            // 4. 清除 Session（如果有）
            if (request.getSession(false) != null) {
                request.getSession().invalidate();
            }

            return R.ok();

        } catch (Exception e) {
            log.warn("用户登出失败：{}", e.getMessage());
            return R.fail(500, "登出失败：" + e.getMessage());
        }
    }

    /**
     * 刷新令牌请求体
     */
    @lombok.Data
    public static class RefreshTokenRequest {
        private String refreshToken;

    }

    /**
     * 从请求上下文解析真实客户端 IP：X-Forwarded-For（取首个）→ X-Real-IP → remoteAddr；无请求返回 null。
     */
    private String resolveIp() {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs == null) {
            return null;
        }
        HttpServletRequest request = attrs.getRequest();
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }
}
