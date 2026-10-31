package com.company.rag.common.constant;

import java.util.Set;

/**
 * 敏感字段名共享词表。
 * <p>
 * 由原先各自漂移的两套表取并集而来（交集仅 password / secret / api_key 三个）：
 * <ul>
 *   <li>{@code DatabaseQueryTool.SENSITIVE_COLUMNS}（11 个）——SQL 查询结果值脱敏</li>
 *   <li>{@code SqlSchemaValidator.SENSITIVE_NAMES}（7 个）——SQL 报错文本里的标识符名脱敏</li>
 * </ul>
 * 两个消费方的脱敏<b>形态</b>不同（遮值 vs 遮名），但词表来源必须唯一，否则任一方单独扩充都会静默漂移。
 * <p>
 * 不含 {@code JwtSecurityValidator} 的弱密钥特征：那组串判定的是"密钥强度是否合格"，
 * 与"字段名是否敏感"语义不同，并入会让本表变成二义表。
 */
public final class SensitiveFields {

    /** 敏感字段名（小写比较）。 */
    public static final Set<String> NAMES = Set.of(
            // 原 DatabaseQueryTool.SENSITIVE_COLUMNS
            "password", "salt", "secret", "email", "phone", "mobile",
            "contact_phone", "contact_mobile", "api_key", "access_token", "refresh_token",
            // 原 SqlSchemaValidator.SENSITIVE_NAMES 中新增的部分
            "passwd", "token", "apikey", "access_key"
    );

    private SensitiveFields() {
    }
}
