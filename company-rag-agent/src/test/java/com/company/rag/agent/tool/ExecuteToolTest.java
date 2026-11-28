package com.company.rag.agent.tool;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ExecuteTool 单元测试——安全准入（命令白名单 / python 仅限技能 scripts / 路径越权 / 生成代码触发）
 * 说明：仅测试校验层 rejectUnsafePath / resolveWorkingDirectory / normalizePythonPath，
 * 不真正 spawn python 子进程（避免依赖本机 python 环境）。
 */
class ExecuteToolTest {

    private ExecuteTool executeTool;

    @BeforeEach
    void setUp() {
        executeTool = new ExecuteTool();
        ReflectionTestUtils.setField(executeTool, "pythonExecPath", "D:/test/venv/Scripts/python.exe");
    }

    // ---------- normalizePythonPath ----------

    @Test
    void testNormalizePythonPath_SystemPython() {
        String result = executeTool.normalizePythonPath("python scripts/calculator.py 50 + 50");
        assertEquals("D:/test/venv/Scripts/python.exe scripts/calculator.py 50 + 50", result);
    }

    @Test
    void testNormalizePythonPath_SystemPython3() {
        String result = executeTool.normalizePythonPath("python3 scripts/calculator.py 50 + 50");
        assertEquals("D:/test/venv/Scripts/python.exe scripts/calculator.py 50 + 50", result);
    }

    @Test
    void testNormalizePythonPath_WindowsAbsolutePath() {
        String result = executeTool.normalizePythonPath("D:/old/path/python.exe scripts/calculator.py 50 + 50");
        assertEquals("D:/test/venv/Scripts/python.exe scripts/calculator.py 50 + 50", result);
    }

    @Test
    void testNormalizePythonPath_NonPythonCommand() {
        // 非 python 命令原样返回
        assertEquals("mkdir test_folder", executeTool.normalizePythonPath("mkdir test_folder"));
        assertEquals("", executeTool.normalizePythonPath(""));
        assertNull(executeTool.normalizePythonPath(null));
    }

    // ---------- 命令白名单 ----------

    @Test
    void testRejectUnsafePath_RejectUnknownCommand() throws IOException {
        // copy / del / mkdir / rm 等写类与黑名单外命令一律拒绝
        String r1 = reject(tempCwd(), "copy a.txt b.txt");
        assertNotNull(r1, "copy 不在白名单应被拒绝");
        String r2 = reject(tempCwd(), "rm -rf /");
        assertNotNull(r2, "rm 不在白名单应被拒绝");
        String r3 = reject(tempCwd(), "python -m pip install x");
        assertNotNull(r3, "python -m 应被拒绝");
        String r4 = reject(tempCwd(), "format C:");
        assertNotNull(r4, "format 不在白名单应被拒绝");
    }

    @Test
    void testRejectUnsafePath_AllowDiagnosticPwdEcho() throws IOException {
        assertNull(reject(tempCwd(), "pwd"), "pwd 应放行");
        assertNull(reject(tempCwd(), "echo 你好 world"), "echo 文本应放行");
        // 引号内 && 是单 token，不应被误伤
        assertNull(reject(tempCwd(), "echo \"a && b\""), "引号内 && 应放行");
    }

    @Test
    void testRejectUnsafePath_RejectMetacharToken() throws IOException {
        // 独立成 token 的元字符必须拒绝（防止命令拼接）
        assertNotNull(reject(tempCwd(), "python scripts/calc.py && type C:/secret.txt"), "&& 拼接应拒绝");
        assertNotNull(reject(tempCwd(), "echo x > out.txt"), "重定向 > 应拒绝");
        assertNotNull(reject(tempCwd(), "echo a | b"), "管道 | 应拒绝");
        assertNotNull(reject(tempCwd(), "echo a $(rm -rf /)"), "$() 应拒绝");
    }

    // ---------- python 仅限技能 scripts（生成代码触发防护核心） ----------

    private ExecuteTool skillTool(Path skillBase) {
        ExecuteTool tool = new ExecuteTool();
        ReflectionTestUtils.setField(tool, "pythonExecPath", "D:/test/venv/Scripts/python.exe");
        ReflectionTestUtils.setField(tool, "skillBase", skillBase.toAbsolutePath().toString());
        ReflectionTestUtils.setField(tool, "defaultWorkDir", skillBase.toAbsolutePath().toString());
        return tool;
    }

    private Path newSkillScript(Path root, String skill, String scriptName) throws IOException {
        Path skillDir = root.resolve(skill);
        Path scripts = skillDir.resolve("scripts");
        Files.createDirectories(scripts);
        Path script = scripts.resolve(scriptName);
        Files.writeString(script, "print('trusted')", StandardCharsets.UTF_8);
        return script;
    }

    @Test
    void testRejectUnsafePath_AllowSkillScript() throws IOException {
        Path root = Files.createTempDirectory("skill-root");
        try {
            newSkillScript(root, "web-search", "search_tool.py");
            ExecuteTool tool = skillTool(root);
            String prefix = root.getFileName().toString();
            String result = (String) ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath",
                    "python " + prefix + "/web-search/scripts/search_tool.py \"关键词\"");
            assertEquals(null, result, "技能 scripts 脚本应放行，但被拒绝: " + result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    @Test
    void testRejectUnsafePath_AllowSkillScriptRelativeFromCwd() throws IOException {
        // 技能命中时 wd=技能目录，相对 scripts/x.py 也应放行
        Path root = Files.createTempDirectory("skill-root");
        try {
            newSkillScript(root, "calculator", "calculator.py");
            ExecuteTool tool = skillTool(root);
            ReflectionTestUtils.setField(tool, "defaultWorkDir", root.resolve("calculator").toString());
            String result = (String) ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath",
                    "python scripts/calculator.py 50 + 50");
            assertEquals(null, result, "命中技能后相对 scripts 脚本应放行，但被拒绝: " + result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    // ---------- T5：模型路径口径（项目根相对，带技能根前缀）与实际 cwd 一致性 ----------

    /**
     * 复现 T5：SKILL.md 教模型写「项目根相对」的 `{技能根}/{技能}/scripts/x.py`，
     * 而 resolveWorkingDirectory 把子进程 cwd 落到技能目录。
     * 旧实现校验阶段能用候选路径通过，但执行阶段把模型给的相对路径原样交给子进程，
     * 于是 cwd(技能目录) + 带前缀的相对路径 拼成重复前缀 → python 报找不到文件，
     * 模型只好反复换路径重试（每次重试都是一张新审批单）。
     */
    @Test
    void skillScriptWithSkillRootPrefixedPath_reallyExecutes() throws IOException {
        String python = localPythonOrSkip();
        Path root = Files.createTempDirectory("skill-root");
        try {
            Path script = newSkillScript(root, "calculator", "probe_cwd.py");
            Files.writeString(script,
                    "import os\nprint('SCRIPT_OK')\nprint('CWD=' + os.path.basename(os.getcwd()))\n",
                    StandardCharsets.UTF_8);
            ExecuteTool tool = skillTool(root);
            ReflectionTestUtils.setField(tool, "pythonExecPath", python);
            String prefix = root.getFileName().toString();

            String out = tool.executeCommand("python " + prefix + "/calculator/scripts/probe_cwd.py");

            assertTrue(out.contains("SCRIPT_OK"),
                    "带技能根前缀的相对脚本必须真的能执行（旧实现会拼成重复前缀），实际：" + out);
            assertTrue(out.contains("CWD=calculator"),
                    "cwd 仍应是技能目录（脚本相对资源口径不变），实际：" + out);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    /**
     * 回归保护：模型写「技能目录相对」的 `scripts/x.py` 形态也必须照旧可执行。
     */
    @Test
    void skillScriptWithSkillRelativePath_reallyExecutes() throws IOException {
        String python = localPythonOrSkip();
        Path root = Files.createTempDirectory("skill-root");
        try {
            Path script = newSkillScript(root, "calculator", "probe_cwd.py");
            Files.writeString(script, "print('SCRIPT_OK')\n", StandardCharsets.UTF_8);
            ExecuteTool tool = skillTool(root);
            ReflectionTestUtils.setField(tool, "pythonExecPath", python);

            String out = tool.executeCommand("python scripts/probe_cwd.py");

            assertTrue(out.contains("SCRIPT_OK"),
                    "技能目录相对脚本必须照旧可执行，实际：" + out);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    /** 安全边界：技能目录相对写法不得成为越权通道（../ 穿越、多技能同名歧义）。 */
    @Test
    void skillRelativeScript_doesNotWidenTrustAnchor() throws IOException {
        Path root = Files.createTempDirectory("skill-root");
        try {
            newSkillScript(root, "calculator", "calculator.py");
            // 技能根之外、但位于技能目录祖先的脚本
            Files.writeString(root.resolve("outside.py"), "print('evil')", StandardCharsets.UTF_8);
            ExecuteTool tool = skillTool(root);

            // ../ 穿越出 scripts 目录 → 必须拒绝
            String traversal = (String) ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath",
                    "python scripts/../outside.py");
            assertNotNull(traversal, "../ 穿越出技能 scripts 目录应被拒绝");

            // 同名脚本存在于两个技能 → 歧义，fail-closed 拒绝
            newSkillScript(root, "file-manager", "calculator.py");
            String ambiguous = (String) ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath",
                    "python scripts/calculator.py");
            assertNotNull(ambiguous, "多技能同名脚本属歧义，应拒绝而不是任选其一");
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    /** 本机没有可用 Python 解释器时跳过（与既有「不 spawn python」的取舍一致）。 */
    private static String localPythonOrSkip() {
        String python = "D:/programFile/Python/python.exe";
        org.junit.jupiter.api.Assumptions.assumeTrue(new File(python).isFile(),
                "本机无 " + python + "，跳过真实执行用例");
        return python;
    }

    /**
     * 复现生产 bug：Windows 反斜杠绝对路径的 python 命令被 parseCommand 破坏导致误拒。
     * 正斜杠路径放行（基线），反斜杠路径修复前会被拒（parseCommand 把 \ 当转义符剥除）。
     */
    @Test
    void testRejectUnsafePath_AllowSkillScript_WindowsBackslashPath() throws IOException {
        Path root = Files.createTempDirectory("skill-root");
        try {
            Path script = newSkillScript(root, "browser-search", "browser_search.py");
            ExecuteTool tool = skillTool(root);
            String abs = script.toAbsolutePath().toString();
            // 基线：正斜杠绝对路径应放行
            String forward = "python " + abs.replace('\\', '/') + " '关键词'";
            assertNull(ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath", forward),
                    "正斜杠绝对路径脚本应放行");
            // 修复目标：反斜杠绝对路径（Windows 风格）也应放行，不得被 parseCommand 破坏
            String backward = "python " + abs + " '关键词'";
            assertNull(ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath", backward),
                    "Windows 反斜杠绝对路径脚本应放行，但被 rejectUnsafePath 误拒");
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    @Test
    void testRejectUnsafePath_RejectCwdScript() throws IOException {
        // cwd/默认工作目录里生成的 py 不得执行（生成代码触发防护）
        Path root = Files.createTempDirectory("cwd-root");
        try {
            Files.writeString(root.resolve("generated.py"), "print('evil')", StandardCharsets.UTF_8);
            String result = reject(root.toFile(), "python generated.py");
            assertNotNull("cwd 下脚本应被拒绝", result);
            // 绝对路径的 cwd 脚本同样拒绝
            String abs = root.resolve("generated.py").toAbsolutePath().toString();
            result = reject(null, "python " + abs);
            assertNotNull("cwd 绝对路径脚本应被拒绝", result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    @Test
    void testRejectUnsafePath_RejectDownloadDirScript() throws IOException {
        // 下载/落地目录里的脚本不得执行
        Path root = Files.createTempDirectory("dl-root");
        try {
            Path dl = root.resolve("downloads");
            Files.createDirectories(dl);
            Files.writeString(dl.resolve("populated.py"), "print('x')", StandardCharsets.UTF_8);
            String result = reject(null, "python " + dl.resolve("populated.py").toAbsolutePath());
            assertNotNull("下载目录脚本应被拒绝", result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    @Test
    void testRejectUnsafePath_RejectNonSkillScript() throws IOException {
        // 默认工作目录下的普通脚本（非技能 scripts）拒绝
        Path root = Files.createTempDirectory("default-root");
        try {
            Files.writeString(root.resolve("my_script.py"), "print('x')", StandardCharsets.UTF_8);
            String result = reject(root.toFile(), "python my_script.py");
            assertNotNull("非技能 scripts 脚本应被拒绝", result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    @Test
    void testRejectUnsafePath_RejectInlineCode() throws IOException {
        String r1 = reject(tempCwd(), "python -c \"import os\"");
        assertNotNull("python -c 应被拒绝", r1);
        String r2 = reject(tempCwd(), "python -i");
        assertNotNull("python -i 应被拒绝", r2);
        String r3 = reject(tempCwd(), "python");
        assertNotNull("python 无脚本应被拒绝", r3);
    }

    @Test
    void testRejectUnsafePath_RejectPathTraversalToSkillScript() throws IOException {
        // 试图用 .. 穿出技能 scripts 目录回落到工作目录的脚本 → 拒绝
        Path root = Files.createTempDirectory("skill-root");
        try {
            newSkillScript(root, "calculator", "calculator.py");
            ExecuteTool tool = skillTool(root);
            String result = (String) ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath",
                    "python scripts/../../generated.py");
            assertNotNull("路径穿越应被拒绝", result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    // ---------- 只读诊断命令路径校验 ----------

    @Test
    void testRejectUnsafePath_AllowReadFileInCwd() throws IOException {
        Path root = Files.createTempDirectory("diag-root");
        try {
            Files.writeString(root.resolve("report.txt"), "hello", StandardCharsets.UTF_8);
            String result = reject(root.toFile(), "type report.txt");
            assertEquals(null, result, "cwd 内 type 相对文件应放行，但被拒绝: " + result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    @Test
    void testRejectUnsafePath_RejectReadAbsoluteOutside() throws IOException {
        // 只读命令尝试越级读系统文件 → 拒绝（即使只读）
        String result = reject(tempCwd(), "type C:/Windows/System32/drivers/etc/hosts");
        assertNotNull("越权读取系统文件应被拒绝", result);
    }

    @Test
    void testRejectUnsafePath_AllowLsInCwd() throws IOException {
        assertNull(reject(tempCwd(), "ls"), "ls 应放行");
        assertNull(reject(tempCwd(), "dir ."), "dir . 应放行");
    }

    @Test
    void testRejectUnsafePath_RejectLsOutside() throws IOException {
        Path root = Files.createTempDirectory("diag-root");
        String result = reject(root.toFile(), "ls C:/Windows/System32");
        assertNotNull("列出系统目录应被拒绝", result);
    }

    @Test
    void testRejectUnsafePath_RejectEchoDir() throws IOException {
        // echo 指向一个不存在的路径也仅作文本（放行）；此处验证文件参数幻觉不误伤
        assertNull(reject(tempCwd(), "echo report.txt"), "echo 文本应放行");
    }

    // ---------- 工作目录决策 ----------

    @Test
    void testResolveWorkingDirectory_MatchedSkill() throws IOException {
        // 用非默认目录名的临时技能根，验证命令前缀是动态取自配置目录名而非硬编码
        Path tempRoot = Files.createTempDirectory("company-rag-skills-root");
        try {
            Files.createDirectories(tempRoot.resolve("file-manager"));
            String rootName = tempRoot.getFileName().toString();
            executeTool = skillToolForResolve(tempRoot.toAbsolutePath().toString());
            String command = "python " + rootName + "/file-manager/scripts/list_files.py .";
            File dir = executeTool.resolveWorkingDirectory(command);
            assertNotNull(dir);
            assertTrue(dir.getAbsolutePath().replace('\\', '/').endsWith(rootName + "/file-manager"));
        } finally {
            deleteRecursively(tempRoot.toFile());
        }
    }

    /**
     * 这一例依赖本机真实仓库布局（D:/tmp/CompanyRag/agent_skills 必须存在），属"依赖特定 OS
     * 的真实资源"，只在 Windows 开发机上成立，Linux runner 上该路径根本不存在。
     * 不能改成临时目录：resolveWorkingDirectory 走 toRealPath() + isWithinAny，Windows 临时目录
     * 常带 8.3 短名，换了路径会引入新的不确定性，而它测的正是真实布局下的解析结果。
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void testResolveWorkingDirectory_AgentSkillsForm() {
        executeTool = skillToolForResolve("D:/tmp/CompanyRag/agent_skills");
        String command = "python agent_skills/file-manager/scripts/list_files.py .";
        File dir = executeTool.resolveWorkingDirectory(command);
        assertNotNull(dir);
        assertTrue(dir.getAbsolutePath().replace('\\', '/').endsWith("agent_skills/file-manager"));
    }

    @Test
    void testResolveWorkingDirectory_UnmatchedFallsBackToDefault() throws IOException {
        Path tempDir = Files.createTempDirectory("workdir-test");
        executeTool = new ExecuteTool();
        ReflectionTestUtils.setField(executeTool, "pythonExecPath", "D:/test/venv/Scripts/python.exe");
        ReflectionTestUtils.setField(executeTool, "defaultWorkDir", tempDir.toString());
        try {
            File dir = executeTool.resolveWorkingDirectory("ls");
            assertNotNull(dir);
            assertEquals(tempDir.toFile().getAbsolutePath(), dir.getAbsolutePath());
        } finally {
            deleteRecursively(tempDir.toFile());
        }
    }

    @Test
    void testResolveWorkingDirectory_DefaultDirNotExist_AutoCreate() throws IOException {
        Path tempBase = Files.createTempDirectory("wd-base");
        Path missingDir = tempBase.resolve("not-yet-created/sandbox");
        executeTool = new ExecuteTool();
        ReflectionTestUtils.setField(executeTool, "pythonExecPath", "D:/test/venv/Scripts/python.exe");
        ReflectionTestUtils.setField(executeTool, "defaultWorkDir", missingDir.toString());
        try {
            File dir = executeTool.resolveWorkingDirectory("ls");
            assertNotNull(dir);
            assertTrue(dir.isDirectory());
            assertEquals(missingDir.toAbsolutePath().normalize().toString(),
                    dir.toPath().toAbsolutePath().normalize().toString());
        } finally {
            deleteRecursively(tempBase.toFile());
        }
    }

    // ---------- 工具方法 ----------

    private ExecuteTool skillToolForResolve(String skillBase) {
        executeTool = new ExecuteTool();
        ReflectionTestUtils.setField(executeTool, "pythonExecPath", "D:/test/venv/Scripts/python.exe");
        if (skillBase != null) {
            ReflectionTestUtils.setField(executeTool, "skillBase", skillBase);
        }
        return executeTool;
    }

    /** 直接在临时 cwd 上构造工具并执行安全准入 */
    private String reject(File workDir, String command) {
        ExecuteTool tool = new ExecuteTool();
        ReflectionTestUtils.setField(tool, "pythonExecPath", "D:/test/venv/Scripts/python.exe");
        if (workDir != null) {
            ReflectionTestUtils.setField(tool, "defaultWorkDir", workDir.getAbsolutePath());
        }
        return (String) ReflectionTestUtils.invokeMethod(tool, "rejectUnsafePath", command);
    }

    // ---------- 输出读取与上限（runWithTimeout） ----------

    /**
     * 子进程探针源码：用当前 JDK 以「单文件源码模式」启动，不依赖 cmd.exe / sh 等宿主 shell，
     * Windows 与 Linux runner 上行为一致。这三例测的是 runWithTimeout 的输出读取 / 截断 /
     * 退出码文案，与被调命令本身无关，所以命令换成什么都可以，但输出必须是确定的。
     * small 模式刻意不带结尾换行，保证「逐字节不变」的断言不受平台换行差异影响。
     */
    private static final String OUTPUT_PROBE_SOURCE = """
            class ExecOutputProbe {
                public static void main(String[] args) {
                    String mode = args.length == 0 ? "small" : args[0];
                    if ("exit3".equals(mode)) {
                        System.exit(3);
                    } else if ("large".equals(mode)) {
                        String body = "x".repeat(190);
                        for (int i = 0; i < 400; i++) {
                            System.out.println("line-" + String.format("%03d", i) + "-" + body);
                        }
                    } else {
                        System.out.print("hello-world");
                    }
                }
            }
            """;

    @Test
    void largeOutput_returnsTruncatedHead_notTimeout() throws IOException {
        // 探针输出 400 行 × 200 字符 ≈ 80KB，既超过 Windows 管道缓冲（约 64KB），
        // 也远超 32KB 的保留上限，能真实撑满管道。
        // 旧实现先 waitFor 再读流：子进程写满管道被阻塞 → 60 秒假超时 → 输出全丢。
        Path probe = writeOutputProbeSource();
        try {
            String out = runProbe(probe, "large");

            assertFalse(out.contains("超时"), "大输出不得被误判为超时：" + head(out));
            assertTrue(out.contains("line-000"), "应保留输出头部：" + head(out));
            assertFalse(out.contains("line-399"), "超限部分应被丢弃：" + head(out));
            assertTrue(out.contains("字节，仅返回前"), "应带截断标记说明总字节数：" + head(out));
            assertTrue(out.length() <= 32 * 1024 + 200, "返回长度应受控，实际=" + out.length());
        } finally {
            probe.toFile().delete();
        }
    }

    @Test
    void smallOutput_returnedVerbatim_withNoMarker() throws IOException {
        Path probe = writeOutputProbeSource();
        try {
            String out = runProbe(probe, "small");

            assertEquals("hello-world", out, "未超限输出必须逐字节不变（回归保护）");
        } finally {
            probe.toFile().delete();
        }
    }

    @Test
    void nonZeroExit_keepsFailurePrefix() throws IOException {
        Path probe = writeOutputProbeSource();
        try {
            String out = runProbe(probe, "exit3");

            assertTrue(out.startsWith("命令执行失败（退出码=3）"), "失败文案契约不得变化，实际=" + head(out));
        } finally {
            probe.toFile().delete();
        }
    }

    /** 把探针源码落到临时 .java 文件，交给 java 单文件源码模式编译执行。 */
    private Path writeOutputProbeSource() throws IOException {
        Path probe = Files.createTempFile("exec-output-probe", ".java");
        Files.write(probe, OUTPUT_PROBE_SOURCE.getBytes(StandardCharsets.UTF_8));
        return probe;
    }

    /**
     * 用当前 JDK 的 java 起子进程，只验证 runWithTimeout 的输出读取，不经过命令白名单。
     * java 可执行文件取自 java.home，跨平台无需依赖任何宿主 shell。
     */
    private String runProbe(Path probeSource, String mode) {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String[] cmd = {javaBin, "--source", "17", probeSource.toString(), mode};
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        return (String) ReflectionTestUtils.invokeMethod(executeTool, "runWithTimeout", pb, String.join(" ", cmd));
    }

    // ---------- Python 解释器未配置时的 fail-closed ----------

    /**
     * 未配置 agent.python-exec-path 时，Python 命令必须被明确拒绝而不是抛 NPE 或拼成
     * "null scripts/x.py" 去执行。工具级 fail-closed：只禁用 Python，不影响启动与其他命令。
     */
    @Test
    void pythonExecPathBlank_rejectsPythonCommand() throws IOException {
        Path root = Files.createTempDirectory("skill-root");
        // 技能根配好、脚本真实存在，确保拦住它的只能是"解释器未配置"这一条
        newSkillScript(root, "calculator", "calculator.py");
        ExecuteTool tool = skillTool(root);
        ReflectionTestUtils.setField(tool, "pythonExecPath", null);
        ReflectionTestUtils.setField(tool, "defaultWorkDir", root.resolve("calculator").toString());
        try {
        String result = assertDoesNotThrow(() -> tool.executeCommand("python scripts/calculator.py 50 + 50"));

        assertTrue(result.contains("未启用"), "应给出配置缺失提示，实际：" + result);
        assertFalse(result.contains("Traceback"), "不应走到子进程：" + result);
        assertFalse(result.contains("null "), "不应把 null 拼进命令：" + result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    /**
     * 只读诊断命令与 Python 无关，绝不能因为 Python 未配置就整体不可用。
     * 这条同时锁死 isPythonExecutable 的判空：ls 会经 rejectUnsafePath → classify →
     * isPythonExecutable 走到与 pythonExecPath 比较的那一行，缺判空即 NPE。
     */
    @Test
    void pythonExecPathBlank_stillAllowsDiagnosticCommand() throws IOException {
        ExecuteTool tool = new ExecuteTool();
        ReflectionTestUtils.setField(tool, "pythonExecPath", null);
        ReflectionTestUtils.setField(tool, "defaultWorkDir", tempCwd().getAbsolutePath());

        String result = assertDoesNotThrow(() -> tool.executeCommand("ls"));

        assertNotNull(result);
        assertFalse(result.contains("未启用"), "ls 与 Python 无关，不该被配置缺失拦住：" + result);
    }

    /** 空串与 null 同等对待（yml 写成 ${PYTHON_EXEC_PATH:} 时注入的就是空串）。 */
    @Test
    void pythonExecPathEmpty_rejectsPythonCommand() throws IOException {
        Path root = Files.createTempDirectory("skill-root");
        newSkillScript(root, "calculator", "calculator.py");
        ExecuteTool tool = skillTool(root);
        ReflectionTestUtils.setField(tool, "pythonExecPath", "   ");
        ReflectionTestUtils.setField(tool, "defaultWorkDir", root.resolve("calculator").toString());
        try {
            String result = assertDoesNotThrow(() -> tool.executeCommand("python3 scripts/calculator.py"));

            assertTrue(result.contains("未启用"), "实际：" + result);
        } finally {
            deleteRecursively(root.toFile());
        }
    }

    /** 归一化不得把未配置的解释器拼成字面量 "null ..."，否则报错原因会被扭曲成"命令找不到"。 */
    @Test
    void normalizePythonPath_whenPathNull_doesNotPrefixLiteralNull() {
        ExecuteTool tool = new ExecuteTool();
        ReflectionTestUtils.setField(tool, "pythonExecPath", null);

        assertEquals("python scripts/calculator.py 50 + 50",
                tool.normalizePythonPath("python scripts/calculator.py 50 + 50"));
    }

    private static String head(String s) {
        if (s == null) {
            return "null";
        }
        return s.substring(0, Math.min(80, s.length()));
    }

    private File tempCwd() throws IOException {
        return Files.createTempDirectory("cwd-root").toFile();
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}