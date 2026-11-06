package com.company.rag.web.filter;

import com.company.rag.common.security.SecurityUser;
import com.company.rag.web.config.DownloadRateLimitProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 下载接口限流：按「身份 + 绝对分钟」分桶计数，超限直接 429，不放行到 controller。
 * <p>
 * 必须注册在 {@code JwtAuthenticationFilter} <b>之后</b>：限流额度要区分匿名与已登录，
 * 而认证信息只有 JWT 过滤器执行完才写入 {@code SecurityContextHolder}。
 * <p>
 * 桶键的时间维度用 <b>绝对分钟数</b>（{@code System.currentTimeMillis() / 60_000}），
 * 绝不可用 {@code LocalDateTime.now().getMinute()} —— 后者值域 0–59 是"小时内的第几分钟"，
 * 10:00 与 11:00 会落进同一个 key，导致额度跨小时碰撞、限流形同虚设。
 * <p>
 * 计数容器用 Caffeine 的 {@code expireAfterWrite} 自动淘汰，无需清理线程；
 * 条目过期即额度归零，天然实现"每分钟窗口"。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DownloadRateLimitFilter extends OncePerRequestFilter {

    private static final String DOWNLOAD_PATH_PREFIX = "/api/download/";

    private final DownloadRateLimitProperties props;

    /** 分钟时钟接缝：生产用字段默认值，测试用 setter 推进时钟以验证跨窗口行为。 */
    private LongSupplier minuteProvider = () -> System.currentTimeMillis() / 60_000L;

    private final Cache<String, AtomicInteger> hits = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(60))
            .maximumSize(10_000)
            .build();

    void setMinuteProvider(LongSupplier minuteProvider) {
        this.minuteProvider = minuteProvider;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith(DOWNLOAD_PATH_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }

        Long userId = currentUserId();
        int quota = userId != null ? props.getAuthenticatedPerMinute() : props.getAnonymousPerMinute();
        String bucketKey = (userId != null ? "auth:" + userId : "anon:" + clientIp(request))
                + ":" + minuteProvider.getAsLong();

        AtomicInteger counter = hits.get(bucketKey, k -> new AtomicInteger());
        // get 的 mapping 函数不会返回 null，但 Caffeine 的加载结果理论上允许被并发淘汰，
        // 此时退回放行比 NPE 打断下载链路更合适。
        if (counter != null && counter.incrementAndGet() > quota) {
            // 日志只带分桶标识，不带文件路径：路径含租户与文档信息，限流告警不该把它写进日志
            log.warn("下载限流触发：bucket={}, quota={}/min", bucketKey, quota);
            response.setStatus(429);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":429,\"message\":\"下载过于频繁，请稍后再试\"}");
            return;
        }

        filterChain.doFilter(request, response);
    }

    /** 已登录返回 userId，匿名返回 null（匿名按 IP 分桶）。 */
    private Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        if (authentication.getPrincipal() instanceof SecurityUser user) {
            return user.getUserId();
        }
        return null;
    }

    /** 取真实来源 IP：反向代理场景下 getRemoteAddr 只会拿到代理地址。 */
    private String clientIp(HttpServletRequest request) {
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
