package com.company.rag.web.filter;

import com.company.rag.common.security.SecurityUser;
import com.company.rag.web.config.DownloadRateLimitProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 下载接口限流单测：直接驱动 {@code doFilter}，不依赖 Spring 容器。
 * 通过包级 setter 注入固定分钟时钟，避免用真实时间导致跨分钟抖动。
 */
class DownloadRateLimitFilterTest {

    private static final String DOWNLOAD_URI = "/api/download/1/report.pdf";

    private DownloadRateLimitProperties props;
    private DownloadRateLimitFilter filter;
    private long currentMinute;

    @BeforeEach
    void setUp() {
        props = new DownloadRateLimitProperties();
        currentMinute = 1_000_000L;
        filter = new DownloadRateLimitFilter(props);
        filter.setMinuteProvider(() -> currentMinute);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletRequest request(String ip) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", DOWNLOAD_URI);
        request.setRequestURI(DOWNLOAD_URI);
        request.setRemoteAddr(ip);
        return request;
    }

    private void loginAs(long userId) {
        SecurityUser user = new SecurityUser(userId, 1001L, List.of(1001L),
                "alice", "pw", "user", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }

    /** 返回 [放行次数, 429 次数] */
    private int[] drive(String ip, int times) throws Exception {
        int passed = 0;
        int limited = 0;
        for (int i = 0; i < times; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(request(ip), response, chain);
            if (response.getStatus() == 429) {
                limited++;
                // 超限绝不能再放行到 controller
                assertEquals(null, chain.getRequest(), "429 时不得调用后续 FilterChain");
            } else {
                passed++;
                assertEquals(DOWNLOAD_URI, uriOf(chain), "放行时必须继续链路");
            }
        }
        return new int[]{passed, limited};
    }

    @Test
    void anonymous_sameIp_sameMinute_appliesAnonymousQuota() throws Exception {
        int[] result = drive("10.0.0.1", props.getAnonymousPerMinute());
        assertEquals(props.getAnonymousPerMinute(), result[0], "额度内应全部放行");
        assertEquals(0, result[1]);

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request("10.0.0.1"), response, chain);
        assertEquals(429, response.getStatus(), "超出匿名额度应返回 429");
        assertEquals(null, chain.getRequest(), "429 时不得调用后续 FilterChain");
    }

    @Test
    void anonymous_differentIp_hasIndependentBuckets() throws Exception {
        drive("10.0.0.1", props.getAnonymousPerMinute());
        int[] other = drive("10.0.0.2", 1);
        assertEquals(1, other[0], "限流按来源 IP 分桶，不应互相牵连");
    }

    @Test
    void authenticated_user_hasHigherQuotaThanAnonymous() throws Exception {
        loginAs(42L);
        int authenticatedCalls = props.getAnonymousPerMinute() + 1;
        int[] result = drive("10.0.0.1", authenticatedCalls);
        assertEquals(authenticatedCalls, result[0], "已登录用户不受匿名额度约束");
        assertEquals(0, result[1]);
    }

    @Test
    void quota_recoversAfterMinuteRollover() throws Exception {
        drive("10.0.0.1", props.getAnonymousPerMinute());
        currentMinute += 1;
        int[] result = drive("10.0.0.1", 1);
        assertEquals(1, result[0], "跨分钟后额度应恢复");
    }

    /**
     * 钉死 epochMinute 语义：必须用「绝对分钟数」而非「小时内的第几分钟」。
     * 若误用 {@code LocalDateTime.now().getMinute()}，推进 60 分钟会落回同一个 "0" 桶，
     * 额度不恢复 ⇒ 本条失败。
     */
    @Test
    void bucketKey_usesAbsoluteMinute_notMinuteOfHour() throws Exception {
        drive("10.0.0.1", props.getAnonymousPerMinute());
        currentMinute += 60; // 模拟跨小时：10:00 → 11:00
        int[] result = drive("10.0.0.1", 1);
        assertEquals(1, result[0], "跨小时后额度必须恢复，说明桶键是绝对分钟数");
    }

    @Test
    void nonDownloadPath_isNotCounted() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents/1");
        request.setRequestURI("/api/documents/1");
        request.setRemoteAddr("10.0.0.1");

        for (int i = 0; i < props.getAnonymousPerMinute() * 3; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(request, response, chain);
            assertTrue(response.getStatus() != 429, "非下载路径不应被限流");
            assertEquals("/api/documents/1", uriOf(chain));
        }
    }

    @Test
    void rateLimitResponse_doesNotLeakFilePath() throws Exception {
        drive("10.0.0.1", props.getAnonymousPerMinute());
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request("10.0.0.1"), response, new MockFilterChain());

        assertEquals(429, response.getStatus());
        String body = response.getContentAsString();
        assertTrue(!body.contains("report.pdf"), "限流响应不得回显文件路径：" + body);
    }

    /** MockFilterChain.getRequest() 声明为 ServletRequest，取 URI 需向下转型。 */
    private String uriOf(MockFilterChain chain) {
        ServletRequest served = chain.getRequest();
        return served == null ? null : ((HttpServletRequest) served).getRequestURI();
    }

    /** 编译期占位：确认 FilterChain 类型可用（避免误用 MockFilterChain 专属 API）。 */
    @Test
    void filterChainTypeIsUsable() throws Exception {
        FilterChain noOp = (req, res) -> {
        };
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request("10.0.0.9"), response, noOp);
        assertEquals(200, response.getStatus());
    }
}
