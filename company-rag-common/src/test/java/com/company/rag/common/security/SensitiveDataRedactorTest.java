package com.company.rag.common.security;

import com.company.rag.common.constant.SensitiveFields;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SensitiveDataRedactor} 单元测试 —— 覆盖正常 / 边界 / 异常场景。
 *
 * <p>有效性主证据是「值特征」组用例：现有工具的入参名（command/sql/keyword 等）无一命中敏感字段名表，
 * 真实密钥只可能藏在参数值里，因此键名规则对当前工具集几乎不生效，必须单独证明值规则真的起作用。
 */
class SensitiveDataRedactorTest {

    /* ---------- 正常：键名规则 ---------- */

    @Test
    void redactMasksSensitiveJsonValue_butKeepsOthersIntact() {
        String out = SensitiveDataRedactor.redact("{\"password\":\"p@ss\",\"keyword\":\"合同\"}");

        assertFalse(out.contains("p@ss"), "敏感值必须被遮盖");
        assertTrue(out.contains("\"password\""), "键名必须保留，否则审批人无法判断风险");
        assertTrue(out.contains("***"));
        assertTrue(out.contains("合同"), "非敏感字段不得被无差别打码");
    }

    @Test
    void redactMasksMapToStringForm_usedByToolCallRecorder() {
        // ToolCallRecorder 记录的是 Map.toString() 形态，不是 JSON
        String out = SensitiveDataRedactor.redact("{password=p@ss123, keyword=合同}");

        assertFalse(out.contains("p@ss123"));
        assertTrue(out.contains("keyword=合同"));
        assertTrue(out.contains(","), "遮盖不应吞掉 Map 形态的分隔符");
    }

    @Test
    void redactCoversBothLegacyWordTables_afterUnion() {
        // apikey 只存在于旧 SqlSchemaValidator.SENSITIVE_NAMES，
        // refresh_token 只存在于旧 DatabaseQueryTool.SENSITIVE_COLUMNS，
        // 两者都被识别才证明并集真的生效。
        String out = SensitiveDataRedactor.redact("{\"apikey\":\"abc12345\",\"refresh_token\":\"def67890\"}");

        assertFalse(out.contains("abc12345"));
        assertFalse(out.contains("def67890"));
    }

    /* ---------- 正常：值特征规则（有效性主证据） ---------- */

    @Test
    void redactMasksBearerTokenInCommandLine() {
        String out = SensitiveDataRedactor.redact(
                "curl -H \"Authorization: Bearer sk-abcdefgh12345678\" http://example.com");

        assertFalse(out.contains("sk-abcdefgh12345678"), "命令行里的密钥必须被遮盖");
        assertTrue(out.contains("curl"), "命令本身必须保留，审批人仍需判断意图");
        assertTrue(out.contains("http://example.com"), "无关部分不得被牵连");
    }

    @Test
    void redactMasksSkPrefixedKey_withoutAnyKeyName() {
        String out = SensitiveDataRedactor.redact("python run.py --api-key sk-abcdefgh12345678");

        assertFalse(out.contains("sk-abcdefgh12345678"));
        assertTrue(out.contains("run.py"));
    }

    @Test
    void redactMasksPasswordAssignmentInSql() {
        String out = SensitiveDataRedactor.redact("UPDATE users SET password='p@ss123' WHERE id=1");

        assertFalse(out.contains("p@ss123"));
        assertTrue(out.contains("UPDATE users"));
    }

    @Test
    void redactDoesNotEatTrailingPunctuationAfterBearer() {
        String out = SensitiveDataRedactor.redact("token: Bearer abcdefgh, then done");

        assertFalse(out.contains("abcdefgh"));
        assertTrue(out.contains(", then done"), "值特征字符类不得吞掉后续普通文本");
    }

    /* ---------- 边界 ---------- */

    @Test
    void redactPassesThroughHarmlessAndBlankInput() {
        assertEquals(null, SensitiveDataRedactor.redact(null));
        assertEquals("", SensitiveDataRedactor.redact(""));
        assertEquals("查询合同条款", SensitiveDataRedactor.redact("查询合同条款"));
        assertEquals("{\"topK\":5,\"question\":\"年假几天\"}",
                SensitiveDataRedactor.redact("{\"topK\":5,\"question\":\"年假几天\"}"));
    }

    @Test
    void redactIsIdempotent() {
        List<String> samples = List.of(
                "{\"password\":\"p@ss\"}",
                "curl -H \"Authorization: Bearer sk-abcdefgh12345678\"",
                "UPDATE users SET password='p@ss123'");

        for (String sample : samples) {
            String once = SensitiveDataRedactor.redact(sample);
            assertEquals(once, SensitiveDataRedactor.redact(once), "重复脱敏结果必须不变：" + sample);
        }
    }

    @Test
    void redactBeforeTruncate_survivesCutOnSensitiveBoundary() {
        // 敏感串恰好跨越截断边界：先截断会把 sk- 前缀留下、值被切断，导致脱敏规则不再命中。
        String raw = "x".repeat(45) + " sk-abcdefgh12345678 tail";
        String cutFirst = SensitiveDataRedactor.redact(raw.substring(0, 50));
        assertTrue(cutFirst.contains("sk-"),
                "证明「先截断」会把密钥切成不再命中特征规则的残片，等于既没脱敏也没删掉——故必须先脱敏后截断");

        String redactedFirst = SensitiveDataRedactor.redact(raw).substring(0, 50);
        assertFalse(redactedFirst.contains("sk-"), "先脱敏后截断不得残留密钥片段");
    }

    @Test
    void knownLimitation_documentedNotSilentlyIgnored() {
        // 能力边界：编码/拼接后的密钥无法靠特征规则识别，用测试固化边界，避免误以为脱敏是万能防线。
        String encoded = "curl --data \"key=" + "c2stYWJjZGVmZ2hpams=" + "\"";

        assertTrue(SensitiveDataRedactor.redact(encoded).contains("c2stYWJjZGVmZ2hpams="),
                "base64 形态当前不覆盖，属已知边界");
    }

    /* ---------- 异常：fail-closed ---------- */

    @Test
    void redactFailsClosed_whenRuleThrows() {
        UnaryOperator<String> brokenRule = s -> {
            throw new IllegalStateException("模拟规则内部异常");
        };

        String out = SensitiveDataRedactor.redact("{\"password\":\"p@ss\"}", List.of(brokenRule));

        assertEquals("[REDACTED]", out, "规则异常时绝不回退原文");
    }

    /* ---------- 词表本身 ---------- */

    @Test
    void sensitiveFieldsUnion_containsBothLegacySets() {
        assertTrue(SensitiveFields.NAMES.contains("password"));
        assertTrue(SensitiveFields.NAMES.contains("salt"), "来自 DatabaseQueryTool");
        assertTrue(SensitiveFields.NAMES.contains("refresh_token"), "来自 DatabaseQueryTool");
        assertTrue(SensitiveFields.NAMES.contains("passwd"), "来自 SqlSchemaValidator");
        assertTrue(SensitiveFields.NAMES.contains("apikey"), "来自 SqlSchemaValidator");
        assertTrue(SensitiveFields.NAMES.contains("access_key"), "来自 SqlSchemaValidator");
        assertEquals(15, SensitiveFields.NAMES.size(), "11 ∪ 7，交集 3（password/secret/api_key）");
    }
}
