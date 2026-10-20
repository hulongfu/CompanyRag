package com.company.rag.common.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 密码编码器行为测试（自洽 round-trip，不依赖任何真实凭据）。
 *
 * <p>历史说明：本测试原为手工验证残留——硬编码了某环境中数据库存储的 BCrypt 哈希与明文
 * （把生产凭据泄露进源码），环境变更后必然失败且无回归价值。已改写为对
 * {@link PasswordEncoder} 契约的自洽验证：encode 产出可被 matches 识别、
 * 错误密码不匹配、同一明文两次 encode 因盐不同而产出不同哈希（抗彩虹表）。</p>
 */
public class PasswordVerificationTest {

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @Test
    public void encodedPasswordMatchesRawInput() {
        String raw = "some-test-password";

        String encoded = passwordEncoder.encode(raw);

        assertTrue(passwordEncoder.matches(raw, encoded),
                "encode 后的哈希应能被同一明文 matches 识别");
    }

    @Test
    public void wrongPasswordDoesNotMatch() {
        String encoded = passwordEncoder.encode("some-test-password");

        assertFalse(passwordEncoder.matches("wrong-password", encoded),
                "错误密码不得匹配");
    }

    @Test
    public void sameRawPasswordProducesDifferentHashes() {
        String raw = "some-test-password";

        String h1 = passwordEncoder.encode(raw);
        String h2 = passwordEncoder.encode(raw);

        assertNotEquals(h1, h2, "BCrypt 每次 encode 应使用不同盐，产出不同哈希");
        assertTrue(passwordEncoder.matches(raw, h1));
        assertTrue(passwordEncoder.matches(raw, h2));
    }
}
