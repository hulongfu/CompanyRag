package com.company.rag.common.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 生产环境配置校验器。
 *
 * 调用形态：在 SpringApplication.run 之前由 CompanyRagApplication.main() 静态调用，
 * 因此不注册为 Spring Bean（容器尚不存在）。
 * 仅当激活 Profile 含 "prod" 时执行 fail-fast 校验；dev / test / 无 profile 全部跳过。
 *
 * 占位符判定口径的唯一定义源在本类（Java 侧）：
 *   常量 CONTAINS_MARKERS / STARTSWITH_MARKERS 即全部判定规则，shell 侧不共享代码。
 *   若后续新增 shell 校验脚本，其标记集合必须与本类常量逐字保持一致，
 *   并由验收第 8 项用同一组样本值双向断言守住漂移。
 */
public final class ProductionConfigValidator {

    private static final Logger log = LoggerFactory.getLogger(ProductionConfigValidator.class);

    /**
     * 占位符标记集合（contains 类）。见设计 §2.2 —— 唯一定义源。
     * 其中 "&lt;" 为宽泛标记：真实口令不应包含尖括号，此为设计 §2.2 既定取舍。
     */
    private static final Set<String> CONTAINS_MARKERS = new HashSet<>(List.of(
            "your-", "your_", "<", "default_"
    ));
    /** 占位符标记集合（startswith 类）。 */
    private static final Set<String> STARTSWITH_MARKERS = new HashSet<>(List.of(
            "sk-your-"
    ));

    /** API Key 变量：prod 必需，仅需 !isPlaceholder。 */
    private static final List<String> API_KEY_VARS = List.of(
            "DASHSCOPE_API_KEY", "SILICONFLOW_API_KEY"
    );
    /** Redis 口令：prod 必需（服务端已强制 requirepass）。 */
    private static final String REDIS_PASSWORD_VAR = "REDIS_PASSWORD";
    /** DB 口令：prod 必需 + 再走弱口令黑名单。 */
    private static final String POSTGRES_PASSWORD_VAR = "POSTGRES_PASSWORD";
    /** JWT 口令：prod 必需 + 走 JwtSecurityValidator 的强度校验。 */
    private static final String JWT_SECRET_VAR = "JWT_SECRET";
    /** NOTES: GRAFANA 由 compose ${VAR:?} 拦截，产线无需在此校验。 */

    /** 数据库弱口令黑名单（真实生产值不得命中）。 */
    private static final List<String> DB_WEAK_PASSWORDS = List.of(
            "company_rag_app123456", "changeme"
    );

    private ProductionConfigValidator() {
        // 工具类，禁止实例化
    }

    /** 生产 Profile 判定（与既有 resolveActiveProfile 语义一致：含 "prod" 即视为生产）。 */
    public static boolean isProd(String activeProfile) {
        return activeProfile != null && activeProfile.toLowerCase().contains("prod");
    }

    /**
     * 占位符判定 —— 唯一定义源，本类常量即全部规则；shell 侧若新增校验脚本须与此逐字一致。
     * 空值 → 占位符；值命中任一标记 → 占位符。
     */
    public static boolean isPlaceholder(String value) {
        if (value == null || value.trim().isEmpty()) {
            return true;
        }
        String v = value.trim();
        for (String marker : STARTSWITH_MARKERS) {
            if (v.startsWith(marker)) {
                return true;
            }
        }
        for (String marker : CONTAINS_MARKERS) {
            if (v.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验入口。任一失败立即抛 IllegalStateException（fail-fast）。
     * 消息只允许含变量名与处置建议，禁止打印原始口令/密钥（违反铁律 R5 / R9）。
     *
     * @param activeProfile 当前激活 profile（可空）
     * @param envLookup     环境变量取值函数（main() 传 System::getProperty）
     */
    public static void validate(String activeProfile, Function<String, String> envLookup) {
        if (!isProd(activeProfile)) {
            log.info("非生产 Profile（{}），跳过配置强校验", activeProfile);
            return;
        }
        log.info("生产 Profile 检测到，开始配置强校验...");

        for (String var : API_KEY_VARS) {
            String v = envLookup.apply(var);
            if (isPlaceholder(v)) {
                throw fail(var, "未配置或为占位符", "请通过环境变量注入真实的 API Key");
            }
            log.info("✓ {} 已配置", var);
        }

        String redisPwd = envLookup.apply(REDIS_PASSWORD_VAR);
        if (isPlaceholder(redisPwd)) {
            throw fail(REDIS_PASSWORD_VAR, "未配置或为占位符", "请通过环境变量注入 Redis 口令");
        }
        log.info("✓ {} 已配置", REDIS_PASSWORD_VAR);

        String dbPwd = envLookup.apply(POSTGRES_PASSWORD_VAR);
        if (isPlaceholder(dbPwd)) {
            throw fail(POSTGRES_PASSWORD_VAR, "未配置或为占位符", "请通过环境变量注入数据库口令");
        }
        String dbPwdTrim = dbPwd.trim();
        if (DB_WEAK_PASSWORDS.contains(dbPwdTrim)) {
            throw fail(POSTGRES_PASSWORD_VAR, "使用了弱口令", "请勿使用默认/示例数据库口令");
        }
        log.info("✓ {} 已配置", POSTGRES_PASSWORD_VAR);

        String jwtSecret = envLookup.apply(JWT_SECRET_VAR);
        if (isPlaceholder(jwtSecret)) {
            throw fail(JWT_SECRET_VAR, "未配置或为占位符", "openssl rand -base64 32");
        }
        validateJwtStrength(jwtSecret);

        log.info("生产配置强校验全部通过");
    }

    /** JWT 强度校验（Base64 + 解码后 ≥ {@link JwtSecurityValidator#MIN_KEY_LENGTH_BYTES} 字节）。阈值与该类共享。 */
    private static void validateJwtStrength(String secret) {
        String trim = secret.trim();
        if (JwtSecurityValidator.isWeakOrExampleKey(trim)) {
            throw fail(JWT_SECRET_VAR, "使用了弱密钥或示例密钥", "openssl rand -base64 32");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(trim);
            if (decoded.length < JwtSecurityValidator.MIN_KEY_LENGTH_BYTES) {
                throw fail(JWT_SECRET_VAR,
                        "Base64 解码后长度不足 " + JwtSecurityValidator.MIN_KEY_LENGTH_BYTES + " 字节",
                        "openssl rand -base64 32 | tr -d '\\n'");
            }
        } catch (IllegalArgumentException e) {
            throw fail(JWT_SECRET_VAR, "不是有效的 Base64 编码", "openssl rand -base64 32 | tr -d '\\n'");
        }
        log.info("✓ {} 已配置且强度合格", JWT_SECRET_VAR);
    }

    private static IllegalStateException fail(String var, String reason, String hint) {
        return new IllegalStateException(
                "【安全警告】" + var + " " + reason + "。\n"
                        + "出于安全考虑，不输出变量实际值。\n"
                        + "处理：" + hint);
    }
}
