package com.company.rag.bootstrap.config;

import com.company.rag.common.security.JwtTokenProvider;
import com.company.rag.mcp.filter.McpSecurityFilter;
import com.company.rag.tenant.service.TenantService;
import com.company.rag.web.config.DownloadRateLimitProperties;
import com.company.rag.web.controller.PageController;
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
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.view.InternalResourceViewResolver;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 页面路由白名单验证（runbook 6.1 第 13 条）。
 *
 * <p>原缺陷：{@link PageController} 声明了 {@code @GetMapping({"/", "/index", "/chat"})}，
 * 但 {@link SecurityConfig} 的页面白名单只有 {@code "/"} 与 {@code "/index"}，
 * 直接访问 {@code /chat} 落入 {@code anyRequest().authenticated()} 被拦成 401。</p>
 *
 * <p>口径限定：standalone MockMvc + 真实 SecurityFilterChain，只验证「授权规则是否放行」，
 * 不起完整 Spring Boot 上下文，故不覆盖模板渲染、其它自动配置与 JwtAuthenticationFilter
 * 之外的过滤器装配。</p>
 */
class SecurityConfigPageWhitelistTest {

    private FilterChainProxy filterChainProxy;

    @BeforeEach
    void setUp() throws Exception {
        JwtTokenProvider jwtTokenProvider = mock(JwtTokenProvider.class);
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

    /**
     * 挂载真实 {@link PageController}，路由集合与线上一致；
     * 页面 handler 返回视图名，standalone 下用 InternalResourceViewResolver 让它解析成功
     * （MockMvc 只记录 forward 不渲染），从而把状态码严格归因到授权规则。
     */
    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(new PageController())
                .setViewResolvers(new InternalResourceViewResolver("/pages/", ".html"))
                .addFilters(filterChainProxy)
                .build();
    }

    @Test
    void chatPageIsReachableWithoutAuthentication() throws Exception {
        mockMvc().perform(get("/chat")).andExpect(status().isOk());
    }

    @Test
    void siblingPageRoutesRemainReachableWithoutAuthentication() throws Exception {
        mockMvc().perform(get("/")).andExpect(status().isOk());
        mockMvc().perform(get("/index")).andExpect(status().isOk());
    }

    @Test
    void businessApiStillRequiresAuthentication() throws Exception {
        // 修复不得顺带放开 /api/**：无认证信息仍须 401
        mockMvc().perform(get("/api/session/sp-1")).andExpect(status().isUnauthorized());
    }

    /**
     * 反向守卫（§51）：未声明的根级 {@code .html} 路径必须 401。
     *
     * <p>历史缺陷：{@code SecurityConfig} 曾有 {@code /*.html} 通配 permitAll，任意根级单段
     * {@code .html} 都被匿名放行 —— 该路径当时返回 404（放行但无 handler）而非 401，
     * 「非 401/403」口径的反射守卫对其永久绿灯。通配收敛为显式条目后本例断言 401：
     * 若有人把通配加回来，本例立刻转红（实得 404），反射守卫也随之恢复对 {@code .html}
     * 路由的判别力。</p>
     */
    @Test
    void undeclaredRootHtmlPathRequiresAuthentication() throws Exception {
        mockMvc().perform(get("/__not-a-route__.html")).andExpect(status().isUnauthorized());
    }

    /**
     * 反射守卫：PageController 声明的每条页面路由都必须能匿名访问。
     * 新增页面路由却忘记加白名单时本例直接转红 —— 本次缺陷正是这类漏配。
     */
    @Test
    void everyPageControllerRouteIsPermittedAnonymously() throws Exception {
        for (String path : declaredPageRoutes()) {
            int httpStatus = mockMvc().perform(get(path)).andReturn().getResponse().getStatus();
            assertThat(httpStatus)
                    .as("PageController 声明的页面路由 %s 被安全白名单漏掉", path)
                    .isNotEqualTo(401)
                    .isNotEqualTo(403);
        }
    }

    @Test
    void vendorAssetsAreReachableWithoutAuthentication() throws Exception {
        int httpStatus = mockMvc().perform(get("/vendor/vue.global.prod.min.js"))
                .andReturn().getResponse().getStatus();
        assertThat(httpStatus)
                .as("/vendor/** 静态资源必须匿名可达（standalone 下 404 属预期，401/403 即放行规则缺失）")
                .isNotEqualTo(401)
                .isNotEqualTo(403);
    }

    /** 直接读 PageController 上的 @GetMapping 值，不依赖 MVC 运行时装配。 */
    private String[] declaredPageRoutes() {
        return Arrays.stream(PageController.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(GetMapping.class))
                .filter(Objects::nonNull)
                .flatMap(mapping -> Arrays.stream(mapping.value()))
                .distinct()
                .sorted()
                .toArray(String[]::new);
    }
}
