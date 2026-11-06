package com.company.rag.bootstrap.config;

import com.company.rag.common.security.JwtTokenProvider;
import com.company.rag.mcp.filter.McpSecurityFilter;
import com.company.rag.tenant.service.TenantService;
import com.company.rag.web.config.DownloadRateLimitProperties;
import com.company.rag.web.filter.DownloadRateLimitFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.config.annotation.ObjectPostProcessor;
import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.password.NoOpPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SSE/Flux 异步收尾时 ASYNC 派发的鉴权验证。
 *
 * <p>复现线上 {@code POST /api/chat/stream} 的报错：Flux 写完后 Tomcat 发起一次 ASYNC 转发，
 * 该转发上 Spring Security 抛 {@code AuthorizationDeniedException: Access Denied}，且因响应已提交
 * 无法转成 401/403，只能在后台刷 ERROR 日志。</p>
 *
 * <p>根因：STATELESS 会话下认证信息只存在于初始 REQUEST 派发的线程级 SecurityContextHolder，
 * 而 {@code OncePerRequestFilter} 默认跳过 ASYNC 派发（{@code shouldNotFilterAsyncDispatch}），
 * JwtAuthenticationFilter 不会在 ASYNC 转发上重建认证信息 → ASYNC 转发被判为匿名 →
 * 被 {@code anyRequest().authenticated()} 拒绝。</p>
 */
class SecurityConfigAsyncDispatchTest {

    private static final String TEST_TOKEN = "test-token";

    private FilterChainProxy filterChainProxy;

    @RestController
    static class AsyncProbeController {
        @PostMapping("/probe/async")
        public Callable<String> probe() {
            return () -> "ok";
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        JwtTokenProvider jwtTokenProvider = mock(JwtTokenProvider.class);
        when(jwtTokenProvider.validateAccessToken(anyString())).thenReturn(true);
        when(jwtTokenProvider.getUserIdFromToken(TEST_TOKEN)).thenReturn(1L);
        when(jwtTokenProvider.getUsernameFromToken(TEST_TOKEN)).thenReturn("tester");
        when(jwtTokenProvider.getTenantIdsFromToken(TEST_TOKEN)).thenReturn(List.of(1L));
        when(jwtTokenProvider.getRoleFromToken(TEST_TOKEN)).thenReturn("admin");
        TenantService tenantService = mock(TenantService.class);
        PasswordEncoder passwordEncoder = NoOpPasswordEncoder.getInstance();

        SecurityConfig securityConfig = new SecurityConfig(
                new JwtAuthenticationFilter(jwtTokenProvider, tenantService),
                new DownloadRateLimitFilter(new DownloadRateLimitProperties()),
                new McpSecurityFilter(jwtTokenProvider, tenantService),
                passwordEncoder,
                username -> {
                    throw new UnsupportedOperationException("本测试不触发用户名密码认证");
                },
                jwtTokenProvider,
                tenantService);

        ObjectPostProcessor<Object> postProcessor = new ObjectPostProcessor<>() {
            @Override
            public <O> O postProcess(O object) {
                return object;
            }
        };
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.refresh();
        Map<Class<?>, Object> sharedObjects = new HashMap<>();
        sharedObjects.put(ApplicationContext.class, context);

        HttpSecurity http = new HttpSecurity(postProcessor,
                new AuthenticationManagerBuilder(postProcessor), sharedObjects);

        filterChainProxy = new FilterChainProxy(securityConfig.securityFilterChain(http));
    }

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(new AsyncProbeController())
                .addFilters(filterChainProxy)
                .build();
    }

    @Test
    void asyncDispatchWithoutSecurityContextIsNotDenied() throws Exception {
        MvcResult started = mockMvc()
                .perform(post("/probe/async").header("Authorization", "Bearer " + TEST_TOKEN))
                .andReturn();

        // 线上 ASYNC 转发跑在另一个容器线程上，STATELESS 下取不到认证信息；
        // 这里清空线程级上下文来忠实复现该前提。
        SecurityContextHolder.clearContext();

        MvcResult finished = mockMvc().perform(asyncDispatch(started)).andReturn();

        // MockMvc 会把过滤器链抛出的异常收进 MvcResult，因此必须显式断言异常与状态码
        Exception dispatchException = finished.getResolvedException();
        assertThat(dispatchException)
                .as("ASYNC 转发不得因取不到认证信息被判 Access Denied")
                .isNull();
        assertThat(finished.getResponse().getStatus())
                .as("ASYNC 转发应保持初始请求的成功状态")
                .isEqualTo(200);
    }

    @Test
    void unauthenticatedInitialRequestStillRejected() throws Exception {
        // 修复不得顺带放开初始 REQUEST 派发：无认证信息仍须被拦截
        mockMvc().perform(post("/probe/async")).andExpect(status().isUnauthorized());
    }
}
