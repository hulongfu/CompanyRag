package com.company.rag.bootstrap.config;

import com.company.rag.common.security.JwtTokenProvider;
import com.company.rag.mcp.filter.McpSecurityFilter;
import com.company.rag.tenant.service.TenantService;
import com.company.rag.web.filter.DownloadRateLimitFilter;
import jakarta.servlet.DispatcherType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;

/**
 * Spring Security 配置类
 * 
 * 主要功能：
 * - 禁用 CSRF（无状态 API）
 * - 配置无状态会话（STATELESS）
 * - 放行公开接口（认证、静态资源、Swagger、健康检查）
 * - 其他请求需要 JWT 认证
 * - 配置 401/403 异常处理
 * - 集成 JwtAuthenticationFilter
 */
@Slf4j
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final DownloadRateLimitFilter downloadRateLimitFilter;
    private final McpSecurityFilter mcpSecurityFilter;
    private final PasswordEncoder passwordEncoder;
    private final UserDetailsService userDetailsService;
    private final JwtTokenProvider jwtTokenProvider;
    private final TenantService tenantService;

    /**
     * 是否放行 Swagger/OpenAPI 文档。
     * 默认 true（开发环境），生产环境通过配置设为 false 避免 API 全景暴露。
     */
    @Value("${rag.security.permit-swagger:true}")
    private boolean permitSwagger;

    /**
     * 独立管理端口（未配置时为 -1，表示与业务端口共用）。
     */
    @Value("${management.server.port:-1}")
    private int managementPort;

    /**
     * 业务端口。与管理端口比对，用于判断两者是否真正分离。
     */
    @Value("${server.port:8080}")
    private int serverPort;

    /**
     * 配置安全过滤链
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            // 禁用 CSRF（无状态 API 不需要）
            .csrf(AbstractHttpConfigurer::disable)
            
            // 配置会话管理为无状态
            .sessionManagement(session -> 
                session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            
            // 配置请求授权规则
            .authorizeHttpRequests(auth -> {
                // ASYNC 转发不做授权：Spring Security 6.4 起 AuthorizationFilter 默认也拦截 ASYNC 派发，
                // 但 STATELESS 会话下 SecurityContext 只在初始 REQUEST 派发写入，SSE/Flux 收尾时的 ASYNC
                // 转发必然取不到认证信息而被判为匿名 → 抛 AuthorizationDeniedException。
                // 此时响应已提交，异常无法转成 401/403，只会刷 ERROR 日志（业务结果不受影响）。
                // 授权在初始 REQUEST 派发已完成一次，ASYNC 转发复用同一 handler，跳过不构成越权通道。
                auth.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll();

                // 放行认证相关接口
                auth.requestMatchers(new AntPathRequestMatcher("/api/auth/**", HttpMethod.POST.name())).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/api/auth/**", HttpMethod.GET.name())).permitAll();

                // 放行登录页面和首页
                auth.requestMatchers(new AntPathRequestMatcher("/")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/login")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/index")).permitAll();
                // /chat 与 / 、/index 是同一个 PageController 路由（@GetMapping({"/", "/index", "/chat"})），
                // 白名单漏掉它会让用户直接访问 /chat 拿到 401，页面框架本身不含敏感数据
                auth.requestMatchers(new AntPathRequestMatcher("/chat")).permitAll();

                // 放行页面路由（页面框架本身不含敏感数据，鉴权在 /api/** 数据接口层完成）
                auth.requestMatchers(new AntPathRequestMatcher("/eval")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/admin")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/documents")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/approval-center")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/mcp-status")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/workflow-definitions")).permitAll();
                // /audit-log.html 原先靠 /*.html 通配匿名放行，通配已删除（§51），改为显式条目。
                // 安全面口径：匿名可达页面清单自此为可枚举的显式集合，将来新增 .html 页面路由
                // 必须同步在此补白名单，否则匿名访问得到 401（SecurityConfigPageWhitelistTest 反射守卫会转红）。
                auth.requestMatchers(new AntPathRequestMatcher("/audit-log.html")).permitAll();

                // 放行静态资源
                auth.requestMatchers(new AntPathRequestMatcher("/static/**")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/public/**")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/assets/**")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/*.js")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/*.css")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/*.ico")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/vendor/**")).permitAll();

                // Swagger UI 和 API 文档：仅开发环境放行（rag.security.permit-swagger=true）。
                // 生产环境（false）不注册放行规则，请求会落入 anyRequest().authenticated() 需认证，避免 API 全景暴露。
                if (permitSwagger) {
                    auth.requestMatchers("/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs/**", "/swagger-resources/**", "/webjars/**").permitAll();
                }

                // 放行错误页面（Swagger 内部资源 404 时会转发到 /error）
                auth.requestMatchers("/error").permitAll();

                // 放行健康检查端点及其探针子路径（/actuator/health、/liveness、/readiness），供 K8s/Docker 健康检查
                auth.requestMatchers(new AntPathRequestMatcher("/actuator/health/**")).permitAll();
                auth.requestMatchers(new AntPathRequestMatcher("/health")).permitAll();

                // 管理端口（management.server.port）的 Prometheus 抓取端点免鉴权：
                // prometheus.yml 无凭据，鉴权会导致每次抓取 401、自定义指标全缺、告警失真（设计 §3.1 根因 0）。
                // 安全前提是管理端口绝不对宿主机发布（compose 用 expose、k8s 仅 containerPort，设计 §3.2）；
                // 业务端口侧仍走下方 authenticated()，指标不会经 8080 对外暴露。
                if (managementPort > 0 && managementPort != serverPort) {
                    auth.requestMatchers(request ->
                            request.getLocalPort() == managementPort
                                    && "/actuator/prometheus".equals(request.getRequestURI())).permitAll();
                }

                // 信息端点和 Prometheus 指标需要认证（避免敏感信息泄露）
                auth.requestMatchers(new AntPathRequestMatcher("/actuator/info")).authenticated();
                auth.requestMatchers(new AntPathRequestMatcher("/actuator/prometheus")).authenticated();
                auth.requestMatchers(new AntPathRequestMatcher("/metrics")).authenticated();

                // 放行 MCP 端点（MCP Server 需要被外部 AI 应用/框架调用）
                auth.requestMatchers(new AntPathRequestMatcher("/mcp/**")).permitAll();

                // 放行下载接口（下载链接是临时生成的，包含租户信息，且有安全检查）
                auth.requestMatchers(new AntPathRequestMatcher("/api/download/**")).permitAll();

                // 其他所有请求需要认证
                auth.anyRequest().authenticated();
            })
            
            // 配置异常处理
            .exceptionHandling(exception -> exception
                // 401 未认证
                .authenticationEntryPoint((request, response, authException) -> {
                    log.warn("认证失败：URI={}, Method={}, Message={}", request.getRequestURI(), request.getMethod(), authException.getMessage());
                    response.setStatus(401);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":401,\"message\":\"未认证或 Token 无效\"}");
                })
                // 403 未授权
                .accessDeniedHandler((request, response, accessDeniedException) -> {
                    log.warn("访问被拒绝：{}", accessDeniedException.getMessage());
                    response.setStatus(403);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":403,\"message\":\"权限不足\"}");
                })
            )
            
            // 添加 JWT 认证过滤器（在用户名密码认证过滤器之前执行）
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
            
            // 添加 MCP 安全过滤器（在 JWT 认证过滤器之前执行，用于 MCP 端点的特殊处理）
            .addFilterBefore(mcpSecurityFilter, JwtAuthenticationFilter.class)

            // 下载限流必须在 JWT 之后：额度区分匿名/已登录，认证信息由 JWT 过滤器写入
            .addFilterAfter(downloadRateLimitFilter, JwtAuthenticationFilter.class);
        
        return http.build();
    }

    /**
     * 配置认证提供者
     */
    @Bean
    public AuthenticationProvider authenticationProvider() {
        DaoAuthenticationProvider authProvider = new DaoAuthenticationProvider();
        authProvider.setUserDetailsService(userDetailsService);
        authProvider.setPasswordEncoder(passwordEncoder);
        return authProvider;
    }

    /**
     * 配置认证管理器
     */
    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }
}
