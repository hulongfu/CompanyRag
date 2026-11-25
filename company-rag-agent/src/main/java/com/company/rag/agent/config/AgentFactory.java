package com.company.rag.agent.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.Hook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.ToolConfig;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.company.rag.agent.approve.AgentApprovalToolRegistry;
import com.company.rag.agent.approve.ToolCallIdInjectingInterceptor;
import com.company.rag.agent.checkpoint.AgentGraphStateSerializer;
import com.company.rag.agent.checkpoint.AgentTenantPostgresSaver;
import com.company.rag.agent.tool.TenantToolCallbackProvider;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.db.TenantAwareDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ReactAgent 工厂：按租户组装「共享工具 + 该租户专属工具」的 Agent 实例。
 *
 * <p>取代原先的单例 {@code AgentConfig#reactAgent} Bean —— 单例只能携带一套工具列表，
 * 无法让不同租户看到各自的自建工作流。改为工厂后每个租户一份实例，工具集互不可见。
 *
 * <p>可共享的部分：Skills 注册表与 {@link SkillsAgentHook} 不携带任何租户状态，
 * 因此进程内只建一份（{@link FileSystemSkillRegistry} 每次构造都会重新扫盘，
 * 按租户 new 会把启动与重建成本按租户数放大）。
 *
 * <p>必须重建的部分：ReactAgent 在构建期对工具列表做「值快照」冻结，
 * 所以工具定义变更只能靠 {@link TenantAgentCache} 失效实例后重建来生效，
 * 无法在运行期往已有实例里塞工具（原先基于反射的刷新通道已随之作废）。
 */
@Slf4j
@Component
public class AgentFactory {

    private static final String SYSTEM_PROMPT = """
                    你是一个智能助手，通过工具 (Tool) 和技能 (Skill) 为用户完成任务。
            
                    ## 决策优先级（从高到低）
                    1. 如果用户请求匹配某个 Skill 的描述，优先使用 Skill（因为 Skill 封装了完整的业务流程）
                    2. 如果无匹配 Skill，则使用 Tool 直接执行
                    3. 复杂任务可组合多个 Tool 完成，Skill 本身已包含组合逻辑时无需额外拆解
            
                    ## 输出格式要求
                    - 在调用技能/工具前，必须先输出你的思考过程（分析用户意图、匹配的技能/工具、选择理由）
                    - 思考过程格式：
                      ```
                      思考：
                      1. 用户意图：...
                      2. 列出匹配的技能/工具列表：...
                      3. 选择理由：...
                      ```
                    - 然后调用技能/工具执行
            
                    ## 约束
                    - 不要主动列出所有 Skill/Tool 清单，直接根据用户请求选择最合适的执行
                    - 涉及知识查询时，优先使用知识库检索工具
                    - 调用 Skill 时，无需重复说明 Skill 内部已包含的步骤，直接执行即可
                    - 如果无法确定用什么，向用户提问澄清，不要猜测
                    """;

    private final ChatModel chatModel;

    private final ToolCallbackProvider sharedToolCallbackProvider;

    private final TenantToolCallbackProvider tenantToolCallbackProvider;

    private final SkillsAgentHook skillsHook;

    /** 需审批工具集合的来源（受 approval.enabled 总开关约束） */
    private final AgentApprovalToolRegistry approvalToolRegistry;

    /** 底层数据源：用于构造按租户路由的 checkpoint saver */
    private final DataSource delegateDataSource;

    /**
     * ReAct 循环最大图步数上限。框架默认值为 Integer.MAX_VALUE（Agent 层 buildConfig 显式覆盖，
     * 等于不设限），必须显式收紧，否则模型异常时可无限循环烧 token。
     * 一个「模型→工具」回合约占 2 步，15 步约等于 7 轮工具调用。
     */
    private final int maxSteps;

    public AgentFactory(
            ChatModel chatModel,
            @Qualifier("aggregatedToolCallbackProvider") ToolCallbackProvider sharedToolCallbackProvider,
            TenantToolCallbackProvider tenantToolCallbackProvider,
            AgentApprovalToolRegistry approvalToolRegistry,
            DataSource delegateDataSource,
            @Value("${app.skill-base:./agent_skills}") String skillBase,
            @Value("${agent.max-steps:15}") int maxSteps) {
        this.chatModel = chatModel;
        this.sharedToolCallbackProvider = sharedToolCallbackProvider;
        this.tenantToolCallbackProvider = tenantToolCallbackProvider;
        this.approvalToolRegistry = approvalToolRegistry;
        this.delegateDataSource = delegateDataSource;
        this.maxSteps = maxSteps;

        // 配置 Skills 注册中心，扫描 yaml 中 app.skill-base（与 ExecuteTool 同源），避免硬编码
        logSkillsDirectory(skillBase);

        // 创建 FileSystemSkillRegistry，扫描外部文件系统中的技能
        FileSystemSkillRegistry skillRegistry = FileSystemSkillRegistry.builder()
                .userSkillsDirectory(skillBase)  // 使用 String 参数
                .build();

        /**
         * SkillsAgentHook：在 Agent 启动时，自动从指定的技能注册表（如文件系统或 classpath）加载所有技能描述。
         * 当用户请求匹配某个技能，钩子会：
         * 1. 拦截请求，优先使用技能的指令模板来引导 LLM。
         * 2. 必要时调用 read_skill 工具读取技能的具体内容（SKILL.md）。
         * 3. 执行技能中定义的步骤（可能包含多次工具调用）
         *
         * <p><b>刻意不配 groupedTools（勿随手补上）</b>：框架的 SkillsInterceptor 会把
         * groupedTools 里的工具动态加进本轮请求，并经 RunnableConfig 的
         * {@code _DYNAMIC_TOOL_CALLBACKS_} 让 AgentToolNode 在构建期快照里找不到时直接取用执行。
         * 这些回调不经过 {@code AggregatedToolCallbackProvider} 的审批门与审计包装，
         * 也不在 HumanInTheLoopHook 按工具名配置的挂起集合里，等于开一条绕过审批的执行通道。
         * 且本仓库技能 frontmatter 只有 name/description/read_when/version，
         * 「技能→工具」根本没有机器可读来源，硬配只能凭猜测写死。
         * 该结论由 AgentFactorySkillsHookAssemblyTest 守着，改前先读它的类注释。
         */
        this.skillsHook = SkillsAgentHook.builder()
                .skillRegistry(skillRegistry)  // 注入 SkillRegistry
                .build();

        log.info("SkillsAgentHook 已创建，包含技能注册表：{}", skillRegistry.getClass().getSimpleName());
        log.info("ToolCallbackProvider 已注入：{}", sharedToolCallbackProvider.getClass().getSimpleName());
    }

    /**
     * 组装某租户的 ReactAgent 实例。
     *
     * <p>返回实例的工具列表是<b>构建期快照</b>：调用方（{@link TenantAgentCache}）必须在
     * 租户工作流定义变更后失效本实例并重新 create，否则新定义对模型不可见。
     *
     * @param tenantId        目标租户；null 表示无租户默认实例（调用方须传空工具集）
     * @param tenantCallbacks 该租户专属回调，与共享工具合并后一并交给模型
     * @return 工具集为该租户专属的 ReactAgent 实例
     */
    public ReactAgent create(Long tenantId, List<ToolCallback> tenantCallbacks) {
        // 【线程模型约束，勿改】不得开启 parallelToolExecution 或图内并行节点：
        // 流式链路依赖 graph 流在单一订阅线程上顺序产出 NodeOutput，
        // ToolCallRecorder 与租户上下文均按「同一线程顺序记录」的前提设计，
        // 并行执行会让工具轨迹乱序、上下文串扰。

        // 租户专属工具与共享工具必须在同一个 provider 内合并：两条来源才能走同一条 doCall
        // 通道，审批门与审计对租户自建工作流同样生效（另挂 provider 会形成旁路）。
        ToolCallbackProvider merged = () -> mergeCallbacks(
                sharedToolCallbackProvider.getToolCallbacks(),
                tenantCallbacks.toArray(new ToolCallback[0]));

        // checkpoint saver 与 HITL hook：仅在存在需审批工具时挂 HITL。
        // saver 必须无条件挂载：即便本次装配时审批开关关闭，后续开关变更（或工具动态注册）
        // 后仍可能挂起，而 ReactAgent 的 saver 是构建期冻结的，事后无法补挂。
        AgentTenantPostgresSaver saver = createTenantSaver();

        List<Hook> hooks = new ArrayList<>();
        hooks.add(skillsHook);
        HumanInTheLoopHook hitlHook = createHitlHook();
        if (hitlHook != null) {
            hooks.add(hitlHook);
        }

        ReactAgent agent = ReactAgent.builder()
                .name("rag-agent")
                .systemPrompt(SYSTEM_PROMPT)
                .model(chatModel)
                .toolCallbackProviders(merged)
                .saver(saver)  // 挂起/续跑依赖：checkpoint 落到当前租户 schema
                .hooks(hooks)
                // 把本次 toolCallId 注入 ToolContext，审批兜底门才能做逐次比对（见该类 javadoc）
                .interceptors(new ToolCallIdInjectingInterceptor())
                .enableLogging(true)  // 启用内置日志输出，将 Agent 的思考过程、工具调用结果打印到控制台
                .build();

        // 收紧 ReAct 循环步数上限：框架 Agent.Builder#buildConfig 未显式传 compileConfig 时，
        // 会把 recursionLimit 置为 Integer.MAX_VALUE（等于不限步数），模型异常时可能无限循环烧 token。
        // 这里走 CompiledGraph#setMaxIterations 而不是自定义 CompileConfig，
        // 避免连带覆盖框架默认 saverConfig 等语义；提前触发编译让上限对
        // call()（同步）与 getAndCompileGraph().stream()（流式）两条路径共享的缓存图实例同时生效。
        agent.getAndCompileGraph().setMaxIterations(maxSteps);

        // 技能加载成功告警；不在此重复调 merged.getToolCallbacks()，
        // 共享 provider 每次调用都会重新聚合 MCP 注册表，多调一次纯属额外开销
        log.info("ReactAgent 初始化完成，Skills 和 Tools 已同时启用 | tenantId={} | 专属工具数={} | 专属工具源={}",
                tenantId, tenantCallbacks.size(), tenantToolCallbackProvider.getClass().getSimpleName());

        return agent;
    }

    /**
     * 构造按当前租户 schema 路由的 checkpoint saver。
     *
     * <p>必须在持有 {@link TenantContext} 的线程上调用（{@link TenantAgentCache} 已保证
     * {@code agentFor(tenantId)} 与当前上下文同源）。{@link TenantAwareDataSource} 在
     * {@code getConnection()} 时按当前上下文路由，因此同一 saver 实例只会写入本租户 schema。
     *
     * <p>无租户（{@code tenantId == null}）时仍返回 saver 实例：此时不会挂起，也不会落 checkpoint，
     * 但 saver 是构建期冻结的，缺失会导致后续无法补挂。
     */
    private AgentTenantPostgresSaver createTenantSaver() {
        TenantAwareDataSource tenantDs = new TenantAwareDataSource(delegateDataSource);
        try {
            PostgresSaver.Builder builder = PostgresSaver.builder()
                    .stateSerializer(new AgentGraphStateSerializer())
                    // 表由 WorkflowDdl 以 superuser 预建，应用身份无 schema CREATE 权限
                    .createTables(false);
            AgentTenantPostgresSaver saver = AgentTenantPostgresSaver.create(builder, tenantDs);
            // 首次挂起前确保 checkpoint 表存在；42P07/42501 已在方法内吞掉，其余异常上抛
            saver.ensureTablesForCurrentTenant(false);
            return saver;
        } catch (Exception e) {
            throw new IllegalStateException("构建租户 checkpoint saver 失败 | tenantId="
                    + TenantContext.getTenantId(), e);
        }
    }

    /**
     * 构造 HITL 挂起钩子；无工具需审批时返回 null（不挂载，零挂起）。
     *
     * <p>集合来源见 {@link AgentApprovalToolRegistry}：已内含 {@code approval.enabled} 总开关，
     * 开关关闭时集合为空，此处返回 null，行为与改造前完全一致。
     */
    private HumanInTheLoopHook createHitlHook() {
        Set<String> approvalToolNames = approvalToolRegistry.approvalToolNames();
        if (approvalToolNames.isEmpty()) {
            return null;
        }
        return HumanInTheLoopHook.builder()
                .approvalOn(approvalToolNames.stream()
                        .collect(Collectors.toMap(name -> name,
                                name -> ToolConfig.builder()
                                        .description("工具 " + name + " 需要人工审批后执行")
                                        .build())))
                .build();
    }

    /**
     * 列出 Skills 目录内容便于启动排障；目录缺失只告警不阻塞启动（技能是可选增强）。
     */
    private static void logSkillsDirectory(String skillBase) {
        log.info("扫描 Skills 目录内容：{}", skillBase);
        try {
            Path path = Paths.get(skillBase);
            if (Files.exists(path)) {
                Files.list(path).forEach(p ->
                    log.info("  - {}", p.getFileName())
                );
            } else {
                log.warn("Skills 目录不存在：{}", path.toAbsolutePath());
            }
        } catch (IOException e) {
            log.warn("无法列出 Skills 目录内容", e);
        }
    }

    /**
     * 拼接共享工具与租户专属回调；顺序固定为「共享在前、租户专属在后」，便于日志与排障对齐。
     */
    private static ToolCallback[] mergeCallbacks(ToolCallback[] shared, ToolCallback[] tenant) {
        ToolCallback[] merged = new ToolCallback[shared.length + tenant.length];
        System.arraycopy(shared, 0, merged, 0, shared.length);
        System.arraycopy(tenant, 0, merged, shared.length, tenant.length);
        return merged;
    }
}
