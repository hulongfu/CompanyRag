package com.company.rag.common.config;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ProductionConfigValidator 单测。
 * 覆盖：正常通过、prod 缺失抛错、弱口令抛错、占位符四标记、dev 豁免。
 * 仅验证静态逻辑，不加载 Spring 容器。
 */
public class ProductionConfigValidatorTest {

    private Map<String, String> env = new HashMap<>();

    private void putAll(String... kv) {
        for (int i = 0; i + 1 < kv.length; i += 2) {
            env.put(kv[i], kv[i + 1]);
        }
    }

    private Function<String, String> lookup() {
        return env::get;
    }

    private static final String STRONG_JWT =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="; // 32 字节强随机，不含占位标记
    private static final String STRONG_DB_PWD = "s3cr3t-ish-not-placeholder-99221!";
    private static final String STRONG_REDIS = "redis-str0ng-99331!";
    private static final String STRONG_KEY = "sk-live-abc1234567890XYZ";

    @Test
    public void prodFullConfig_passes() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD,
            "JWT_SECRET", STRONG_JWT
        );
        // 正常场景不应抛异常
        ProductionConfigValidator.validate("prod", lookup());
    }

    @Test
    public void prodMissingJwt_throws() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        assertTrue(ex.getMessage().contains("JWT_SECRET"));
    }

    @Test
    public void prodMissingDbPassword_throws() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "JWT_SECRET", STRONG_JWT
        );
        assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
    }

    @Test
    public void prodPlaceholderDefaultDashscope_throws() {
        // default_dashscope_api_key 是 application-prod.yml:22 的真实 yml 默认值 —— 最易漏的哨兵
        putAll(
            "DASHSCOPE_API_KEY", "default_dashscope_api_key",
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD,
            "JWT_SECRET", STRONG_JWT
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        assertTrue(ex.getMessage().contains("DASHSCOPE_API_KEY"));
    }

    @Test
    public void prodWeakDbPassword_throws() {
        // company_rag_app123456 是设计 §2.3 明确要求拦截的弱口令
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", "company_rag_app123456",
            "JWT_SECRET", STRONG_JWT
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        // 同时断言"弱口令"，锁定命中的是 DB_WEAK_PASSWORDS 黑名单分支而非占位符分支
        assertTrue(ex.getMessage().contains("POSTGRES_PASSWORD"));
        assertTrue(ex.getMessage().contains("弱口令"));
    }

    @Test
    public void prodMissingRedisPassword_throws() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "POSTGRES_PASSWORD", STRONG_DB_PWD,
            "JWT_SECRET", STRONG_JWT
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        assertTrue(ex.getMessage().contains("REDIS_PASSWORD"));
    }

    @Test
    public void weakKeyBlacklist_coversChangeme() {
        // 直接锁定黑名单本身，防止 changeme 条目被误删后仍被长度校验掩盖
        assertTrue(JwtSecurityValidator.isWeakOrExampleKey("changeme"));
        assertTrue(JwtSecurityValidator.isWeakOrExampleKey("ChangeMe"));
    }

    @Test
    public void prodWeakJwtChangeme_throws() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD,
            // 合法 Base64（解码后 36 字节 ≥ 32）、原文与解码结果均含 "changeme" 的串：
            // 长度校验放行，只能由 JwtSecurityValidator 的弱密钥黑名单拦下
            "JWT_SECRET", "changemeABCDEFGHJKLMNPQRSTUVWXYZ0123456789ABCDEF"
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        // 断言"弱密钥"，锁定命中的是黑名单分支而非 Base64 长度分支
        assertTrue(ex.getMessage().contains("弱密钥"));
    }

    @Test
    public void devMissingConfig_doesNotThrow() {
        // dev 豁免：缺 key 也不应抛
        putAll("SPRING_PROFILES_ACTIVE", "dev");
        ProductionConfigValidator.validate("dev", lookup());
    }

    @Test
    public void noProfile_doesNotThrow() {
        ProductionConfigValidator.validate(null, lookup());
    }

    // ---- 占位符判定（同样本双向断言的一半：Java 侧）----
    @Test
    public void isPlaceholder_coversAllMarkers() {
        assertTrue(ProductionConfigValidator.isPlaceholder("your_dashscope_api_key_here"));   // your_
        assertTrue(ProductionConfigValidator.isPlaceholder("sk-your-dashscope-api-key"));     // sk-your-
        assertTrue(ProductionConfigValidator.isPlaceholder("default_dashscope_api_key"));     // default_
        assertTrue(ProductionConfigValidator.isPlaceholder("<your_strong_database_password_here>")); // <
        assertTrue(ProductionConfigValidator.isPlaceholder(""));
        assertTrue(ProductionConfigValidator.isPlaceholder(null));
        assertFalse(ProductionConfigValidator.isPlaceholder(STRONG_DB_PWD));
    }
}
