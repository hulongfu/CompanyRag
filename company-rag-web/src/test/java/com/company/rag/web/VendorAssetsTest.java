package com.company.rag.web;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 静态资源随包守卫（spec §5.2 第 2 条）。
 * 口径：只证明资源已复制进 target/classes 且能被 classpath 读到、字节与源站一致；
 * 最终 fat jar 的 BOOT-INF/lib 嵌套解析由 Task 7 的 jar 内校验与 HTTP 冒烟覆盖。
 */
class VendorAssetsTest {

    private record Expected(long bytes, String sha256) {}

    private static final Map<String, Expected> BASELINE = new LinkedHashMap<>();

    static {
        BASELINE.put("vue.global.prod.min.js", new Expected(144109L,
                "173e4a0c8fa4c5af6ae229174a2841f0644f5b2a0c4f4cb5a49de418c15c17e4"));
        BASELINE.put("element-plus.full.min.js", new Expected(951787L,
                "3bf23bf41a921fbb0cebfa2861002507a0c605977848dc5e29715a03139a10fb"));
        BASELINE.put("element-plus.css", new Expected(319600L,
                "39cb8b2fe02b818cc64e24e410faccc9638263c6433e00ae575649435b685eed"));
        BASELINE.put("element-plus-icons.global.min.js", new Expected(217769L,
                "6c28d4df4693988a29789d7e640315d47b7c86e7d824464c9fdd94a87ce9ee8d"));
    }

    @Test
    void allVendorAssetsArePresentWithExactBytesAndSha256() throws Exception {
        assertThat(BASELINE).hasSize(4);
        for (Map.Entry<String, Expected> entry : BASELINE.entrySet()) {
            ClassPathResource resource =
                    new ClassPathResource("static/vendor/" + entry.getKey());
            assertThat(resource.exists())
                    .as("classpath 缺少 %s", entry.getKey())
                    .isTrue();
            assertThat(resource.contentLength())
                    .as("%s 字节数", entry.getKey())
                    .isEqualTo(entry.getValue().bytes());
            try (InputStream in = resource.getInputStream()) {
                assertThat(sha256(in))
                        .as("%s SHA256", entry.getKey())
                        .isEqualTo(entry.getValue().sha256());
            }
        }
    }

    private static String sha256(InputStream in) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
