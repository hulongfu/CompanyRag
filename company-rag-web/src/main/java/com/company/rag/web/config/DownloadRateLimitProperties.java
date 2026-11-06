package com.company.rag.web.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 下载接口限流额度（每分钟）。
 * <p>
 * 匿名额度低是因为 {@code /api/download/**} 在 SecurityConfig 中是 permitAll：
 * 下载链接虽含租户信息且有一次性校验，但仍可被外部脚本高频枚举试探。
 * <p>
 * 必须带 {@code @Component}：本仓库无 {@code @EnableConfigurationProperties}，
 * 只写 {@code @ConfigurationProperties} 不会注册成 bean。
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.download-rate-limit")
public class DownloadRateLimitProperties {

    /** 匿名（按来源 IP）每分钟可下载次数 */
    private int anonymousPerMinute = 10;

    /** 已登录（按 userId）每分钟可下载次数 */
    private int authenticatedPerMinute = 60;
}
