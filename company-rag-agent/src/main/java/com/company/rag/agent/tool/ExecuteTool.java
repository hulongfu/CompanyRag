package com.company.rag.agent.tool;

import com.company.rag.common.model.AuditLogContext;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.context.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * MCP 工具 - 执行受约束的系统命令
 *
 * 安全模型（取代旧的"substring 黑名单 + 前缀白名单"）：
 * 1. 命令白名单：只允许 python 与少量只读诊断命令（ls/dir/pwd/type/cat/echo），白名单外一律拒绝。
 * 2. 无 Shell：所有执行基于 ProcessBuilder 直 exec / Java 进程内处理，永不经过 cmd /c、/bin/sh -c，
 *    因此 &&、;、|、$()、反引号、通配符展开等 shell 语义天然不被解释。
 * 3. python 特判：只执行"技能 scripts 目录"下的预审批脚本（真实存在、canonical 解析后仍落于 scripts 内），
 *    绝不执行 cwd/默认工作目录/下载目录下由生成或上传产生的脚本，杜绝"生成代码后执行"。
 * 4. 只读诊断命令：不做任何写操作，可访问路径被限制在受信任根内（cwd、各技能 scripts、登记的信任目录）。
 *
 * 防御思路：既然威胁模型为"LLM/用户相对可信 + 仅内部 RAG Agent 编排"，且只运行可信预审批脚本，
 * 无需 OS 级沙箱即可闭环——信任锚是技能 scripts 目录内容，故该目录必须只读、版本受控。
 */
@Slf4j
@Component
public class ExecuteTool implements AgentTool {

    // 命令超时时间（秒）；web-search 等网络请求需要更长时间，设置为 60 秒
    private static final int COMMAND_TIMEOUT_SECONDS = 60;

    // 进程内只读查看文本文件的最大字节数，防止一次性读取超大文件
    private static final long MAX_DIAG_READ_BYTES = 64 * 1024;

    /**
     * 命令输出返回给 LLM 的最大字节数（约 8K Token）。
     * 不设上限会让一条命令的完整输出直接进入上下文，造成 Token 失控与上下文溢出。
     */
    private static final long MAX_OUTPUT_RETAINED_BYTES = 32 * 1024;

    /** 进程正常退出后等待读线程收尾的上限（毫秒），用于读完管道尾部缓冲。 */
    private static final long DRAIN_JOIN_NORMAL_MS = 2000;

    /** 强杀进程后等待读线程退出的上限（毫秒）。 */
    private static final long DRAIN_JOIN_AFTER_KILL_MS = 1000;

    /**
     * Python 解释器路径。未配置即为空：此时 Python 技能执行整体禁用（fail-closed），
     * 不再回落到任何开发机默认路径 —— 那会让生产镜像在解释器缺失/错位时静默执行错误的解释器。
     * 本地开发需显式注入 PYTHON_EXEC_PATH。
     */
    @Value("${agent.python-exec-path:#{null}}")
    private String pythonExecPath;

    // 技能根目录。由 app.skill-base 配置（yml 默认 ${AGENT_SKILL_BASE:./agent_skills}），
    // 命令中的技能前缀即取自该配置目录名，避免在代码里硬编码目录名。
    @Value("${app.skill-base:#{null}}")
    private String skillBase;

    // 未匹配任何技能时的默认工作目录（未配置或不存时回退 user.dir）
    @Value("${app.default-work-dir:#{null}}")
    private String defaultWorkDir;

    // 登记的受信任目录白名单（逗号分隔）；仅放行只读诊断访问，不放行 python 脚本执行
    @Value("${app.trusted-dirs:}")
    private String trustedDirs;

    @Autowired
    private AuditLogService auditLogService;

    /**
     * 启动期显式暴露配置缺失：Python 执行被禁用而非静默失败，但不阻断启动
     * （测试上下文与临时实例不应因缺少解释器而起不来）。
     */
    @PostConstruct
    void warnIfPythonExecutionDisabled() {
        if (pythonExecPath == null || pythonExecPath.isBlank()) {
            log.error("未配置 agent.python-exec-path，Python 技能执行已禁用；"
                    + "只读诊断命令（ls/dir/pwd/type/cat/echo）仍可用。需要启用时请注入 PYTHON_EXEC_PATH。");
        }
    }

    @Override
    public String getName() {
        return "execute";
    }

    @Override
    public String getDescription() {
        return "执行受约束的命令：Python 技能脚本，或只读诊断命令（ls/dir/pwd/type/cat/echo）。仅允许技能 scripts 目录下的预审批 Python 脚本；诊断命令只读。";
    }

    @Override
    public Map<String, Object> getParameterSchema() {
        Map<String, Object> schema = new java.util.HashMap<>();
        schema.put("type", "object");
        String skillPrefix = skillDirName();
        String example;
        if (!skillPrefix.isEmpty()) {
            example = "要执行的命令，例如：python " + skillPrefix
                    + "/calculator/scripts/calculator.py 50 + 50，或 ls，或 type config.yaml";
        } else {
            example = "要执行的命令，例如：python <技能根目录>/calculator/scripts/calculator.py 50 + 50，"
                    + "或 ls，或 type config.yaml";
        }
        schema.put("properties", Map.of(
                "command", Map.of(
                        "type", "string",
                        "description", example
                )
        ));
        schema.put("required", new String[]{"command"});
        return schema;
    }

    @Override
    public boolean requiresApproval() {
        // 动作类工具：执行受约束命令（对外部系统/工作目录有副作用），需人工确认业务恰当性。
        // 审批门是叠加的"人肉确认"层，不削弱/替代下方命令白名单与脚本路径的硬校验。
        return true;
    }

    @Override
    public String execute(Map<String, Object> params) {
        String command = params != null ? (String) params.get("command") : null;
        if (command == null || command.trim().isEmpty()) {
            return "错误：命令不能为空";
        }
        return executeCommand(command);
    }

    /**
     * 执行受约束命令（@Tool 注解版本，供 Spring AI 自动调用）
     *
     * @param command 要执行的命令
     * @return 命令执行结果
     */
    @Tool(
        name = "execute",
        description = """
            执行受约束的命令。
            
            允许的命令（命令白名单）：
            - Python 技能脚本：python <技能根目录名>/{技能名}/scripts/xxx.py [参数]    仅限预审批技能脚本，禁止 -c/-m/-i 内联代码
            - 只读诊断命令：ls / dir [路径]、pwd、type / cat <文件>、echo <文本>
            
            安全约束：
            - 只允许上述白名单命令；系统写类命令（copy/move/del/mkdir/rm 等）一律拒绝，文件操作请用 file-manager
            - 不使用 shell（无管道/重定向/命令组合/通配符展开/环境变量展开）
            - Python 脚本只能来自技能 scripts 目录，且必须真实存在；cwd、默认工作目录与下载目录的脚本一律拒绝
            - 危险/写类命令被禁止
            - 交互式命令（需要用户输入的）不支持
            - 只读诊断命令可访问的路径被限制在受信任根内（cwd、各技能 scripts、登记的信任目录）
            - 超时限制：60 秒
            """
    )
    public String executeCommand(
            @ToolParam(description = "要执行的命令", required = true) String command) {
        log.info("执行命令：{}", command);

        // 命令白名单 + 元字符 + 路径校验（null 表示通过）
        String rejectedReason = rejectUnsafePath(command);
        if (rejectedReason != null) {
            log.warn("命令被拒绝：{}，原因：{}", command, rejectedReason);
            recordExecuteAudit(command, "拒绝：" + rejectedReason);
            return "错误：" + rejectedReason;
        }

        // Python 未配置时拒绝 Python 命令（工具级 fail-closed，不影响只读诊断命令）。
        // 必须排在 rejectUnsafePath 之后：那条链路内部已调用 classify，判空 fix 是前置条件。
        // 已知边界：形如 "env python x.py" 的首 token 不是 python，会绕过本预检，
        // 但最终仍在 rejectUnsafePath 的 UNKNOWN 分支被拒，fail-closed 语义不变，仅文案不指向配置缺失。
        if ((pythonExecPath == null || pythonExecPath.isBlank()) && looksLikePythonCommand(command)) {
            log.warn("未配置 agent.python-exec-path，拒绝执行 Python 命令：{}", command);
            recordExecuteAudit(command, "拒绝：Python 执行未启用");
            return "错误：Python 技能执行未启用（未配置 agent.python-exec-path）";
        }

        // 路径归一化：将所有 python 命令替换为配置的 python 路径
        String normalizedCommand = normalizePythonPath(command);
        String[] tokens = parseCommand(normalizedCommand);
        CmdKind kind = classify(tokens[0]);

        String result;
        switch (kind) {
            case PYTHON:
                result = runPython(command, tokens);
                break;
            case LIST:
            case READ:
                result = runDiagnostic(command, kind, tokens);
                break;
            case PWD:
                result = runPwd(command);
                break;
            case ECHO:
                result = runEcho(tokens);
                break;
            default:
                result = "错误：命令不在白名单";
        }
        recordExecuteAudit(command, null);
        return result;
    }

    /**
     * 记录命令执行审计：命令为敏感操作，无论放行或拒绝均异步落审计（失败不抛出）。
     * detail 用于记录原始命令；拒绝场景补充拒绝原因。
     */
    private void recordExecuteAudit(String command, String rejectDetail) {
        try {
            String detail = rejectDetail != null
                    ? "拒绝执行命令：%s，原因：%s".formatted(command, rejectDetail)
                    : "执行命令：" + command;
            auditLogService.recordAsync(AuditLogContext.builder()
                    .actionType("EXECUTE_TOOL")
                    .targetType("tool")
                    .targetId(getName())
                    .detail(detail)
                    .tenantId(TenantContext.getTenantId() != null ? String.valueOf(TenantContext.getTenantId()) : null)
                    .userId(TenantContext.getUserId())
                    .build());
        } catch (Exception e) {
            log.warn("命令审计记录失败，不影响命令执行：{}", command, e);
        }
    }

    /**
     * 命令首 token 是否形如 Python 解释器。判定只看 token 本身，<strong>不依赖 pythonExecPath</strong>，
     * 否则在未配置（本方法正是要处理该场景）时会自我短路。
     */
    private boolean looksLikePythonCommand(String command) {
        String[] tokens = parseCommand(command);
        if (tokens.length == 0) {
            return false;
        }
        String first = unquote(tokens[0]).toLowerCase();
        return first.equals("python") || first.equals("python3")
                || first.contains("python.exe") || first.contains("pythonw.exe")
                || first.matches(".*[/\\\\]python3?[w]?$");
    }

    /**
     * 命令分类 RM
     */
    private enum CmdKind { PYTHON, LIST, READ, PWD, ECHO, UNKNOWN }

    /**
     * 根据命令第一个 token 判断命令类别
     */
    private CmdKind classify(String firstToken) {
        if (isPythonExecutable(firstToken)) {
            return CmdKind.PYTHON;
        }
        String lower = firstToken.toLowerCase();
        switch (lower) {
            case "ls":
            case "dir":
                return CmdKind.LIST;
            case "type":
            case "cat":
                return CmdKind.READ;
            case "pwd":
                return CmdKind.PWD;
            case "echo":
                return CmdKind.ECHO;
            default:
                return CmdKind.UNKNOWN;
        }
    }

    /**
     * 命令级安全准入：命令白名单 + token 级元字符拒绝 + 按命令分发路径校验。
     * 这是替换旧 isCommandSafe / rejectUnsafePath / containsShellMetachar 的统一入口。
     *
     * @param command 原始命令
     * @return 拒绝原因；null 表示安全放行
     */
    String rejectUnsafePath(String command) {
        if (command == null || command.isBlank()) {
            return "命令为空";
        }
        String[] tokens = parseCommand(command);
        if (tokens.length == 0) {
            return "命令为空";
        }
        CmdKind kind = classify(tokens[0]);
        if (kind == CmdKind.UNKNOWN) {
            return "命令不在白名单，仅允许 python 及只读诊断命令（ls/dir/pwd/type/cat/echo）";
        }

        // token 级元字符拒绝（独立 token 形式的 shell 复合/重定向符，杜绝命令拼接）
        String metaReason = rejectMetacharTokens(tokens);
        if (metaReason != null) {
            return metaReason;
        }

        switch (kind) {
            case PYTHON:
                if (tokens.length < 2) {
                    return "python 命令缺少脚本路径";
                }
                return rejectPythonScript(tokens[1]);
            case LIST:
                return tokens.length > 1
                        ? rejectDiagnosticPath(tokens[1], command, /*mustBeDir*/ true)
                        : null;
            case READ:
                if (tokens.length < 2) {
                    return "读文件命令缺少文件路径";
                }
                return rejectDiagnosticPath(tokens[1], command, false);
            default:
                // pwd / echo 无路径操作
                return null;
        }
    }

    /**
     * 拒绝任何独立成 token 的 shell 复合/重定向元字符。
     * 基于 token 而非 substring：引号内的 "a && b" 是单个 token，不会被误伤。
     */
    private String rejectMetacharTokens(String[] tokens) {
        for (String token : tokens) {
            if (token.startsWith("$(") || token.equals("`")
                    || token.equals(";") || token.equals("&&") || token.equals("||")
                    || token.equals("|") || token.equals(">") || token.equals(">>")
                    || token.equals("<") || token.startsWith("${")) {
                return "命令不允许包含 shell 复合/重定向元字符：" + token
                        + "（不使用 shell，仅允许单条进程内/直 exec 命令）";
            }
        }
        return null;
    }

    /**
     * python 特判：脚本 token 必须真实存在并 canonical 解析后仍落于某技能 scripts 目录内，
     * 且不得使用解释器内联选项（-c/-m/-i）。cwd / 默认工作目录 / 下载目录的脚本一律拒绝。
     */
    private String rejectPythonScript(String scriptToken) {
        String clean = unquote(scriptToken);
        if (clean.isEmpty()) {
            return "python 脚本路径为空";
        }
        // 拒绝解释器内联选项：必须执行脚本文件
        if (clean.startsWith("-")) {
            return "python 命令不允许使用解释器选项执行内联代码（如 -c/-m/-i），必须执行脚本文件";
        }

        // 允许的 python 根 = 所有技能 scripts 目录（canonical）
        List<Path> allowedScriptRoots = skillScriptRoots();
        if (allowedScriptRoots.isEmpty()) {
            return "未配置任何技能脚本目录，无法执行 python 脚本";
        }
        if (resolveSkillScript(clean, allowedScriptRoots) != null) {
            return null;
        }
        return "python 脚本必须位于某技能 scripts 目录且真实存在（cwd/默认工作目录/下载目录的脚本一律拒绝）：" + clean;
    }

    /**
     * 把命令里的脚本 token 解析成「已通过信任校验」的 canonical 绝对路径，未命中返回 null。
     * <p>
     * 校验与执行必须共用同一套解析（{@link #rejectPythonScript} 与 {@link #runPython} 都调本方法）：
     * 模型按 SKILL.md 的口径写「项目根相对」的 {@code {技能根}/{技能}/scripts/x.py}，
     * 而子进程 cwd 是技能目录，若把该相对路径原样交给子进程，就会拼成
     * {@code 技能目录/{技能根}/{技能}/scripts/x.py} 这种重复前缀而必然失败，
     * 模型只能反复换路径重试（每次重试都是一张新审批单）。绝对化后两套口径统一。
     *
     * @param clean             已去引号的脚本 token
     * @param allowedScriptRoots 信任锚：各技能 scripts 目录的 canonical 路径
     */
    private Path resolveSkillScript(String clean, List<Path> allowedScriptRoots) {
        List<java.io.File> candidates = buildScriptCandidates(clean);
        Path trusted = firstTrustedCandidate(candidates, allowedScriptRoots);
        if (trusted != null) {
            return trusted;
        }
        // 绝对路径没有「技能目录相对写法」这一层兜底，直接失败
        if (new java.io.File(clean).isAbsolute()) {
            return null;
        }
        return resolveBySkillDirRelative(clean, allowedScriptRoots);
    }

    /**
     * 构造脚本候选文件：绝对路径直接取；相对路径按技能根与工作目录分别解析。
     * 调用方已保证 skillBase 已配置。
     */
    private List<java.io.File> buildScriptCandidates(String clean) {
        List<java.io.File> candidates = new ArrayList<>();
        java.io.File rawFile = new java.io.File(clean);
        if (rawFile.isAbsolute()) {
            candidates.add(rawFile);
            return candidates;
        }
        // 命令形如 {配置技能根目录名}/{name}/scripts/x.py，
        // 需剥掉配置目录名前缀再定位到技能目录；无此前缀则原样保留。
        java.io.File skillBaseFile = new java.io.File(skillBaseDir());
        String stripped = clean;
        String prefix = skillDirName();
        if (!prefix.isEmpty() && stripped.startsWith(prefix + "/")) {
            stripped = stripped.substring(prefix.length() + 1);
        }
        candidates.add(new java.io.File(skillBaseFile, stripped));
        candidates.add(new java.io.File(skillBaseFile, clean));
        java.io.File wd = resolveWorkingDirectory(clean);
        if (wd != null) {
            candidates.add(new java.io.File(wd, clean));
        }
        return candidates;
    }

    /**
     * 返回第一个「真实存在且 canonical 后落在信任锚内」的候选，未命中返回 null。
     */
    private Path firstTrustedCandidate(List<java.io.File> candidates, List<Path> allowedScriptRoots) {
        for (java.io.File candidate : candidates) {
            if (!candidate.exists()) {
                continue;
            }
            Path real;
            try {
                real = candidate.toPath().toRealPath();
            } catch (IOException e) {
                continue;
            }
            if (isWithinAny(real, allowedScriptRoots)) {
                return real;
            }
        }
        return null;
    }

    /**
     * 技能目录相对写法（如 scripts/x.py）：cwd 之外的兜底，按「技能目录名 + 相对路径」在
     * 所有技能目录内查找，唯一命中才放行。多技能同名脚本视为歧义，fail-closed 拒绝。
     * 信任锚不变：命中项仍必须 canonical 后落在某技能 scripts 目录内。
     */
    private Path resolveBySkillDirRelative(String clean, List<Path> allowedScriptRoots) {
        List<Path> matched = new ArrayList<>();
        for (Path scriptsRoot : allowedScriptRoots) {
            Path candidate = scriptsRoot.getParent().resolve(clean).normalize();
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            try {
                Path real = candidate.toRealPath();
                if (isWithinAny(real, allowedScriptRoots) && !matched.contains(real)) {
                    matched.add(real);
                }
            } catch (IOException e) {
                // 忽略无法解析的候选
            }
        }
        return matched.size() == 1 ? matched.get(0) : null;
    }

    /**
     * 只读诊断命令路径校验：目标路径 canonical 后必须落在受信任根内。
     *
     * @param shellCmd 用于判定默认工作目录
     */
    private String rejectDiagnosticPath(String pathToken, String shellCmd, boolean mustBeDir) {
        String clean = unquote(pathToken);
        if (clean.isEmpty()) {
            return "路径为空";
        }
        java.io.File wd = resolveWorkingDirectory(shellCmd);
        if (wd == null) {
            wd = new java.io.File(System.getProperty("user.dir"));
        }
        Path resolved = resolveWithinRoots(clean, wd);
        if (resolved == null) {
            return clean + " 不在受信任的只读路径范围内（仅 cwd、各技能 scripts、登记的信任目录），拒绝访问";
        }
        if (mustBeDir && !Files.isDirectory(resolved)) {
            return clean + " 不是目录";
        }
        if (!mustBeDir && !Files.isRegularFile(resolved)) {
            return clean + " 不是常规文件";
        }
        return null;
    }

    /**
     * 执行 python 脚本（进程外直 exec，无 shell）。
     */
    private String runPython(String command, String[] tokens) {
        // tokens[0] 已被 normalize 为 python 解释器路径，直接作为 argv
        String[] commandParts = tokens;

        // 脚本 token 统一替换为「校验阶段已确认落在技能 scripts 内」的 canonical 绝对路径：
        // 子进程 cwd 是技能目录，模型给的相对路径若原样传入会按 cwd 二次拼接（重复前缀必失败）。
        // 解析失败时保持原样（校验阶段已放行，理论上不会走到这里），由子进程报错，不改变安全语义。
        Path resolvedScript = resolveSkillScript(unquote(tokens[1]), skillScriptRoots());
        if (resolvedScript != null) {
            commandParts = tokens.clone();
            commandParts[1] = resolvedScript.toString();
        }
        log.debug("归一化后命令：{}", String.join(" ", commandParts));

        java.io.File workingDir = resolveWorkingDirectory(command);
        ProcessBuilder processBuilder = new ProcessBuilder(commandParts);
        processBuilder.redirectErrorStream(true);

        // 白名单重建子进程环境：默认 ProcessBuilder.environment() 会把父进程全部环境变量（含
        // JWT_SECRET / DASHSCOPE_API_KEY 等密钥）同样拷贝给子进程。系统只运行可信预审批技能脚本，
        // 但为避免密钥随脚本扩散，这里清空后仅保留脚本运行必需的最小变量集，再注入技能根目录。
        // 保留项取舍：PATH/SystemRoot/SystemDrive 为解释器与 Windows 运行必需；TEMP/TMP/LANG/
        // PYTHONIOENCODING/USERPROFILE/HOME 为 Python 标准库与编码解析所用，缺失会导致乱码或功能异常。
        java.util.Map<String, String> env = processBuilder.environment();
        env.clear();
        copyEnv(env, "PATH");
        copyEnv(env, "SystemRoot");
        copyEnv(env, "SystemDrive");
        copyEnv(env, "TEMP");
        copyEnv(env, "TMP");
        copyEnv(env, "LANG");
        copyEnv(env, "PYTHONIOENCODING");
        copyEnv(env, "USERPROFILE");
        copyEnv(env, "HOME");
        // 向技能脚本（含 file-manager）注入技能根目录，使其能动态识别 scripts 信任锚做只读守卫，避免脚本内硬编码路径
        String skillBasePath = skillBaseDir();
        if (skillBasePath != null) {
            env.put("AGENT_SKILL_BASE", skillBasePath);
        }
        // 注入默认工作目录（app.default-work-dir，独立沙箱），让 file-manager 等写文件技能把产物放到
        // 该目录而非技能/项目目录，避免污染技能目录或项目代码
        String workDirPath = defaultWorkDir;
        if (workDirPath != null && !workDirPath.isBlank()) {
            env.put("AGENT_WORK_DIR", workDirPath);
        }
        if (workingDir != null) {
            processBuilder.directory(workingDir);
            log.debug("设置工作目录：{}", workingDir.getAbsolutePath());
        } else {
            log.debug("未设置工作目录，沿用父进程工作目录");
        }
        return runWithTimeout(processBuilder, String.join(" ", commandParts));
    }

    /**
     * 仅当源环境存在时，将其值放入子进程环境白名单（复制该键），用于最小化子进程暴露的敏感环境变量。
     */
    private void copyEnv(java.util.Map<String, String> env, String key) {
        String value = System.getenv(key);
        if (value != null) {
            env.put(key, value);
        }
    }

    /**
     * 只读诊断命令的进程内实现（不产生子进程，天然无 shell 语义、无写操作）。
     */
    private String runDiagnostic(String command, CmdKind kind, String[] tokens) {
        java.io.File wd = resolveWorkingDirectory(command);
        if (wd == null) {
            wd = new java.io.File(System.getProperty("user.dir"));
        }
        String target = tokens.length > 1 ? unquote(tokens[1]) : ".";
        Path resolved = resolveWithinRoots(target, wd);
        if (resolved == null) {
            return "错误：路径不在受信任的只读范围内：" + target;
        }

        if (kind == CmdKind.LIST) {
            if (!Files.isDirectory(resolved)) {
                return "错误：不是目录：" + target;
            }
            try (java.util.stream.Stream<Path> stream = Files.list(resolved)) {
                List<String> names = stream.map(p -> p.getFileName().toString()).sorted()
                        .collect(Collectors.toList());
                return "目录条目（" + names.size() + "）：" + String.join(", ", names);
            } catch (IOException e) {
                log.error("列出目录失败：{}", resolved, e);
                return "错误：列出目录失败：" + e.getMessage();
            }
        }

        // READ（type/cat）：只读查看文本文件
        if (!Files.isRegularFile(resolved)) {
            return "错误：不是常规文件：" + target;
        }
        try {
            long size = Files.size(resolved);
            if (size > MAX_DIAG_READ_BYTES) {
                return "错误：文件过大（" + size + " 字节），仅允许查看 " + MAX_DIAG_READ_BYTES + " 字节以内";
            }
            return new String(Files.readAllBytes(resolved), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("读取文件失败：{}", resolved, e);
            return "错误：读取文件失败：" + e.getMessage();
        }
    }

    private String runPwd(String command) {
        java.io.File wd = resolveWorkingDirectory(command);
        return "当前工作目录：" + (wd != null ? wd.getAbsolutePath() : System.getProperty("user.dir"));
    }

    private String runEcho(String[] tokens) {
        if (tokens.length < 2) {
            return "echo 无内容";
        }
        return String.join(" ", Arrays.copyOfRange(tokens, 1, tokens.length));
    }

    /**
     * 统一执行 ProcessBuilder 并读取输出，带超时。
     * <p>
     * 输出必须由独立守护线程边跑边读：若等 waitFor 返回后再读，子进程输出超过管道缓冲
     * （Windows 约 64KB）就会写阻塞，表现为"假超时"且已产生输出一并丢失。
     */
    private String runWithTimeout(ProcessBuilder processBuilder, String displayCommand) {
        OutputCapture capture = new OutputCapture();
        try {
            Process process = processBuilder.start();
            Thread drainThread = new Thread(() -> drainOutput(process, capture), "execute-tool-output-drain");
            drainThread.setDaemon(true);
            drainThread.start();

            boolean completed = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                drainThread.join(DRAIN_JOIN_AFTER_KILL_MS);
                log.warn("命令执行超时（{}秒）：{}", COMMAND_TIMEOUT_SECONDS, displayCommand);
                // 已捕获的输出对排查有价值，不能因为超时就整体丢弃
                String partial = capture.text();
                return "错误：命令执行超时（超过 " + COMMAND_TIMEOUT_SECONDS + " 秒）"
                        + (partial.isEmpty() ? "" : "，已捕获部分输出：\n" + partial);
            }
            // 进程已退出，给读线程读完管道尾部缓冲的时间
            drainThread.join(DRAIN_JOIN_NORMAL_MS);

            int exitCode = process.exitValue();
            String output = capture.text();
            log.info("命令执行完成，退出码={}, 输出长度={}", exitCode, output.length());
            if (exitCode == 0) {
                return output.isEmpty() ? "命令执行成功，无输出" : output;
            }
            return "命令执行失败（退出码=" + exitCode + "）:\n" + output;
        } catch (IOException e) {
            log.error("命令执行失败：{}", displayCommand, e);
            return "命令执行失败：" + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("命令执行被中断：{}", displayCommand, e);
            return "命令执行被中断";
        }
    }

    /**
     * 读线程主体：持续读到流结束。超过上限后只计数不再拼接，但必须继续读，
     * 否则子进程依旧会被管道缓冲阻塞，问题回到原点。
     */
    private void drainOutput(Process process, OutputCapture capture) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                capture.appendLine(line);
            }
        } catch (IOException e) {
            // 超时强杀会让流提前关闭，属正常终止路径，不能记 ERROR 污染告警
            log.debug("命令输出流提前结束（进程可能已被终止）：{}", e.getMessage());
        }
    }

    /**
     * 子进程输出累积器：保留前 {@value #MAX_OUTPUT_RETAINED_BYTES} 字节，其余只统计总量。
     * 未超限时输出内容与逐行拼接结果完全一致。
     */
    private static final class OutputCapture {

        private final StringBuilder retained = new StringBuilder();

        /** 已保留字节数。 */
        private long retainedBytes;

        /** 输出总字节数（含被丢弃部分）。 */
        private long totalBytes;

        private boolean overflowed;

        synchronized void appendLine(String line) {
            // +1 是行分隔符，与旧实现 joining("\n") 的字节量保持一致
            long lineBytes = line.getBytes(StandardCharsets.UTF_8).length + 1L;
            totalBytes += lineBytes;
            if (retainedBytes + lineBytes > MAX_OUTPUT_RETAINED_BYTES) {
                overflowed = true;
                return;
            }
            retained.append(line).append('\n');
            retainedBytes += lineBytes;
        }

        synchronized String text() {
            String body = retained.length() > 0 && retained.charAt(retained.length() - 1) == '\n'
                    ? retained.substring(0, retained.length() - 1)
                    : retained.toString();
            if (!overflowed) {
                return body;
            }
            String marker = "（输出共 " + totalBytes + " 字节，仅返回前 " + retainedBytes + " 字节）";
            return body.isEmpty() ? marker : body + "\n" + marker;
        }
    }

    /**
     * 所有技能 scripts 目录的 canonical 路径集合（已存在的才纳入）。
     */
    private List<Path> skillScriptRoots() {
        List<Path> roots = new ArrayList<>();
        String basePath = skillBaseDir();
        if (basePath == null) {
            return roots;
        }
        java.io.File baseDir = new java.io.File(basePath);
        java.io.File[] skillDirs = baseDir.listFiles();
        if (skillDirs == null) {
            return roots;
        }
        for (java.io.File skillDir : skillDirs) {
            if (!skillDir.isDirectory()) {
                continue;
            }
            java.io.File scriptsDir = new java.io.File(skillDir, "scripts");
            if (!scriptsDir.isDirectory()) {
                continue;
            }
            try {
                roots.add(scriptsDir.toPath().toRealPath());
            } catch (IOException e) {
                log.warn("技能脚本目录无法解析 canonical 路径，跳过：{}", scriptsDir.getAbsolutePath());
            }
        }
        return roots;
    }

    /**
     * 将路径 token（相对或绝对）解析到受信任根内；命中则返回 canonical 路径，否则返回 null。
     * 相对路径以工作目录为基准解析，与进程实际 cwd 保持一致。
     */
    private Path resolveWithinRoots(String clean, java.io.File wd) {
        java.io.File raw = new java.io.File(clean);
        java.io.File abs = raw.isAbsolute() ? raw : new java.io.File(wd, clean);
        if (!abs.exists()) {
            return null;
        }
        Path real;
        try {
            real = abs.toPath().toRealPath();
        } catch (IOException e) {
            return null;
        }
        List<Path> roots = diagnosticRoots(wd);
        if (isWithinAny(real, roots)) {
            return real;
        }
        return null;
    }

    /**
     * 只读诊断命令允许的根：cwd + 各技能 scripts + 登记的信任目录。
     */
    private List<Path> diagnosticRoots(java.io.File wd) {
        List<Path> roots = new ArrayList<>();
        try {
            roots.add(wd.toPath().toRealPath());
        } catch (IOException e) {
            roots.add(wd.toPath().toAbsolutePath().normalize());
        }
        roots.addAll(skillScriptRoots());
        if (trustedDirs != null && !trustedDirs.isBlank()) {
            for (String dir : trustedDirs.split(",")) {
                String trimmed = dir.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                java.io.File tf = new java.io.File(trimmed);
                if (!tf.exists()) {
                    continue;
                }
                try {
                    roots.add(tf.toPath().toRealPath());
                } catch (IOException e) {
                    // 跳过无法解析的信任目录
                }
            }
        }
        return roots;
    }

    private boolean isWithinAny(Path real, List<Path> roots) {
        for (Path root : roots) {
            if (real.startsWith(root)) {
                return true;
            }
        }
        return false;
    }

    private String unquote(String token) {
        if (token == null) {
            return "";
        }
        String clean = token;
        if (clean.length() >= 2) {
            char first = clean.charAt(0);
            char last = clean.charAt(clean.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                clean = clean.substring(1, clean.length() - 1);
            }
        }
        return clean;
    }

    /**
     * 判断是否为 python 解释器 token（python/python3/*.exe/绝对路径结尾 python）。
     */
    private boolean isPythonExecutable(String token) {
        if (token == null) {
            return false;
        }
        String lower = token.toLowerCase();
        if (lower.equals("python") || lower.equals("python3")) {
            return true;
        }
        if (lower.contains("python.exe") || lower.contains("pythonw.exe")) {
            return true;
        }
        if (lower.matches(".*[/\\\\]python3?[w]?$")) {
            return true;
        }
        // 判空是承重逻辑：所有命令的首 token 都会经 classify 走到这里，
        // 未配置解释器时缺判空会让 ls/pwd 这类诊断命令一起 NPE。
        return pythonExecPath != null && lower.equals(pythonExecPath.toLowerCase());
    }

    /**
     * 替换命令中的 Python 路径为配置的 python-exec-path。
     * 支持 python / python3 开头、Windows 绝对路径（python.exe/pythonw.exe）、Unix 路径。
     * 非 python 命令原样返回。
     */
    String normalizePythonPath(String command) {
        if (command == null || command.isEmpty()) {
            return command;
        }
        // 未配置解释器时不做归一化：否则会把命令拼成字面量 "null x.py"，
        // 让真实原因（配置缺失）被扭曲成"命令找不到"。
        if (pythonExecPath == null || pythonExecPath.isBlank()) {
            return command;
        }
        String normalized = command;
        if (normalized.startsWith("python ") || normalized.startsWith("python3 ")) {
            String scriptAndArgs = normalized.substring(normalized.indexOf(' ') + 1);
            normalized = pythonExecPath + " " + scriptAndArgs;
            log.debug("替换 Python 命令：{} → {}", command, normalized);
            return normalized;
        }
        if (normalized.matches("^[A-Za-z]:.*python[w]?\\.exe\\s+.*")) {
            int firstSpace = normalized.indexOf(' ');
            if (firstSpace > 0) {
                normalized = pythonExecPath + " " + normalized.substring(firstSpace + 1);
                log.debug("替换 Windows Python 路径：{} → {}", command, normalized);
                return normalized;
            }
        }
        if (normalized.matches("^[/\\\\].*python3?[w]?\\s+.*")) {
            int firstSpace = normalized.indexOf(' ');
            if (firstSpace > 0) {
                normalized = pythonExecPath + " " + normalized.substring(firstSpace + 1);
                log.debug("替换 Unix Python 路径：{} → {}", command, normalized);
                return normalized;
            }
        }
        return command;
    }

    /**
     * 将命令行解析为参数数组（引号感知）。与旧版一致，处理引号、转义与空白切分，
     * 使 `100 * 25` 中的 `*` 原样作为参数传递，绝不被当作元字符/通配符。
     */
    private String[] parseCommand(String command) {
        if (command == null || command.isBlank()) {
            return new String[0];
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        char quoteChar = 0;
        boolean hasToken = false;

        // 方案B：无 shell（ProcessBuilder 直 exec），命令不做字符转义。
        // 反斜杠 \ 一律作为普通字符保留，避免 Windows 路径（D:\tmp\...）被破坏；
        // 引号仅用于分割含空格的单 token，不参与转义。路径中的反斜杠由 new File() 原样识别。
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inQuote) {
                if (c == quoteChar) {
                    inQuote = false;
                    quoteChar = 0;
                } else {
                    // 引号内反斜杠同样保留（Windows 路径），不做转义
                    current.append(c);
                }
            } else {
                if (c == '"' || c == '\'') {
                    inQuote = true;
                    quoteChar = c;
                    hasToken = true;
                } else if (Character.isWhitespace(c)) {
                    if (hasToken) {
                        tokens.add(current.toString());
                        current.setLength(0);
                        hasToken = false;
                    }
                } else {
                    current.append(c);
                    hasToken = true;
                }
            }
        }
        if (hasToken || inQuote) {
            tokens.add(current.toString());
        }
        return tokens.toArray(new String[0]);
    }

    /**
     * 解析命令的工作目录，采用三段式回退：
     * 1. 命令匹配到技能 → 技能目录
     * 2. 未匹配技能 → 配置的默认工作目录（app.default-work-dir，自动创建）
     * 3. 默认目录不可用 → null
     */
    java.io.File resolveWorkingDirectory(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        String skillDir = detectSkillWorkingDirectory(command);
        if (skillDir != null) {
            return new java.io.File(skillDir);
        }
        if (defaultWorkDir != null && !defaultWorkDir.isBlank()) {
            java.io.File defaultDir = new java.io.File(defaultWorkDir);
            if (!defaultDir.exists()) {
                try {
                    java.nio.file.Files.createDirectories(defaultDir.toPath());
                    log.info("默认工作目录不存在，已自动创建：{}", defaultDir.getAbsolutePath());
                } catch (IOException e) {
                    log.error("创建默认工作目录失败：{}", defaultDir.getAbsolutePath(), e);
                }
            }
            if (defaultDir.isDirectory()) {
                return defaultDir;
            }
            log.warn("默认工作目录不可用，回退到父进程工作目录：{}", defaultWorkDir);
        }
        return null;
    }

    /**
     * 从命令文本中检测命中的技能目录（{配置技能根目录名}/{name}/ 写法）。
     */
    private String detectSkillWorkingDirectory(String command) {
        String prefix = skillDirName();
        if (prefix.isEmpty()) {
            return null;
        }
        java.util.regex.Pattern pattern =
                java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(prefix) + "/([^/]+)/");
        java.util.regex.Matcher matcher = pattern.matcher(command);
        if (matcher.find()) {
            String skillName = matcher.group(1);
            java.io.File skillDir = new java.io.File(skillBaseDir(), skillName);
            if (skillDir.isDirectory()) {
                return skillDir.getAbsolutePath();
            }
            log.warn("技能目录不存在，忽略技能匹配：{}", skillDir.getAbsolutePath());
        }
        return null;
    }

    /** 技能根目录的绝对路径；未配置 app.skill-base 时返回 null（表示无技能，python 一律拒绝）。 */
    private String skillBaseDir() {
        if (skillBase == null || skillBase.isBlank()) {
            return null;
        }
        return new java.io.File(skillBase).getAbsolutePath();
    }

    /** 技能根目录的目录名，作为命令中技能前缀；未配置时返回空串。 */
    private String skillDirName() {
        String base = skillBaseDir();
        if (base == null) {
            return "";
        }
        return new java.io.File(base).getName();
    }
}