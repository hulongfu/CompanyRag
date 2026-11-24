package com.company.rag.agent.service;

import com.company.rag.agent.config.DownloadConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §7-18 落盘面：{@code sessionId} 含特殊字符时，下载文件必须仍留在本租户目录内。
 *
 * <p><b>为什么单独测这里</b>：{@code sessionId} 全链路无字符白名单（{@code ChatRequest} 只有
 * {@code @NotBlank} + {@code @Size(max=128)}），而 {@code DownloadTool} 把它直接拼成目录片段
 * {@code session-{sessionId}} 交给 {@code Path.resolve}。修复前的真实后果有两层：
 * <ol>
 *   <li><b>越界写</b>：{@code sess/../..} 让文件落到 {@code tenant-N} 之外，其它租户凭
 *       {@code getFilePath} 就能读到；</li>
 *   <li><b>写得出下不动</b>：带 {@code ".."} 的 sessionId 生成的 fileId 会被
 *       {@code getFilePath} 的 {@code ".."} 检查拒绝，文件躺在磁盘上永远取不回。</li>
 * </ol>
 * 另外 Windows 上 {@code | * < > : "} 与控制符会让建目录当场抛 {@code InvalidPathException}，
 * 表现为工具调用莫名失败。本类把这三层一次性钉死。
 */
class DownloadServiceSessionIdPathTest {

    private static final Long TENANT_ID = 1001L;

    /** 覆盖 §7-18 的字符面：相对段、分隔符、控制符、SQL 元字符、emoji、中文、空格、通配符。 */
    @ParameterizedTest
    @ValueSource(strings = {
            "sess/../..",
            "sess\\..\\..",
            "sess/../../escape",
            "..",
            "....//",
            "sess\nname",
            "sess\tname",
            "sess\r\nname",
            "sess'\";DROP TABLE--",
            "会话 中文 id",
            "🌐emoji",
            " leading-and-trailing ",
            "sess|cmd&&ls",
            "sess*C?*",
            "sess%00",
            "sess:#128",
    })
    void specialSessionIdNeverEscapesTenantDirectory(String sessionId) throws IOException {
        Path baseDir = Files.createTempDirectory("rag-download-base");
        DownloadService service = serviceWithBaseDir(baseDir);

        String fileId = service.createDownloadFile(TENANT_ID, sessionId, "正文", "note.md", "text/markdown");

        assertNotNull(fileId, "特殊 sessionId 不得让落盘失败，实际 sessionId=" + sessionId);
        Path stored = service.getFilePath(fileId);
        assertNotNull(stored, "🔴 §7-18：文件写得出却凭 fileId 取不回（下载链接失效）。"
                + "sessionId=" + sessionId + "，fileId=" + fileId);
        assertTrue(stored.normalize().startsWith(baseDir.toAbsolutePath().normalize()),
                "🔴 §7-18：文件落到 baseDir 之外。sessionId=" + sessionId + "，实际=" + stored);
        assertTrue(stored.normalize().startsWith(tenantRoot(baseDir)),
                "🔴 §7-18：文件越出本租户目录，构成跨租户可读。sessionId=" + sessionId + "，实际=" + stored);
    }

    /**
     * 普通 sessionId 必须原样成目录：会话目录同时是 fileId 的一部分，
     * 任何「顺手改写正常值」都会让已下发的下载链接失效。
     */
    @Test
    void ordinarySessionIdStillBecomesSessionDirectory() throws IOException {
        Path baseDir = Files.createTempDirectory("rag-download-base");
        DownloadService service = serviceWithBaseDir(baseDir);

        String fileId = service.createDownloadFile(TENANT_ID, "s-plain-1", "正文", "note.md", "text/markdown");

        assertTrue(fileId.contains("session-s-plain-1"),
                "普通 sessionId 应原样成目录，实际 fileId=" + fileId);
        assertNotNull(service.getFilePath(fileId));
    }

    /** 中文 sessionId 属于合法输入（\p{L}），必须保留原文而不是被整体替换掉。 */
    @Test
    void cjkSessionIdIsPreservedNotWholesaleReplaced() throws IOException {
        Path baseDir = Files.createTempDirectory("rag-download-base");
        DownloadService service = serviceWithBaseDir(baseDir);

        String fileId = service.createDownloadFile(TENANT_ID, "会话中文", "正文", "note.md", "text/markdown");

        assertTrue(fileId.contains("session-会话中文"),
                "中文 sessionId 应原样保留，实际 fileId=" + fileId);
        assertNotNull(service.getFilePath(fileId));
    }

    /**
     * {@code sessionId} 为 null 时不建会话子目录（保持修复前语义），
     * 避免清洗逻辑把「无会话」误变成「共享的 session-_ 目录」。
     */
    @Test
    void nullSessionIdStillSkipsSessionDirectory() throws IOException {
        Path baseDir = Files.createTempDirectory("rag-download-base");
        DownloadService service = serviceWithBaseDir(baseDir);

        String fileId = service.createDownloadFile(TENANT_ID, null, "正文", "note.md", "text/markdown");

        assertTrue(fileId.split("/").length == 3,
                "null sessionId 应为 date/tenant/file 三段，实际 fileId=" + fileId);
        assertNotNull(service.getFilePath(fileId));
    }

    private static Path tenantRoot(Path baseDir) {
        String dateDir = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        return baseDir.toAbsolutePath().normalize().resolve(dateDir).resolve("tenant-" + TENANT_ID);
    }

    private static DownloadService serviceWithBaseDir(Path baseDir) {
        DownloadConfig config = new DownloadConfig();
        config.setBaseDir(baseDir.toString());
        DownloadService service = new DownloadService(config);
        // 生产由 @PostConstruct 建根目录，测试里手工触发一次
        service.init();
        return service;
    }
}
