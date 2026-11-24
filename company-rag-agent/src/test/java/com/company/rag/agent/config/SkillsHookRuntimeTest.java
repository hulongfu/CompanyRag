package com.company.rag.agent.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §7-13：{@code skillsHook} 运行期是否真的生效。
 *
 * <p><b>为什么不能用装配断言代替</b>：{@code AgentFactory} 只是把
 * {@link SkillsAgentHook} 塞进 {@code ReactAgent.builder().hooks(...)}，
 * 「挂上了」与「跑起来有效果」是两件事——框架的 {@code SkillsAgentHook.beforeAgent()}
 * 只在 {@code autoReload} 时 reload 注册表，真正的能力在它的
 * {@code getModelInterceptors()} 返回的 {@code SkillsInterceptor} 里：
 * 该拦截器每轮调模型前把技能清单拼进 system prompt，并按历史里的 {@code read_skill}
 * 调用把该技能绑定的工具动态加入本轮工具列表。拦截器若没被框架接走，Agent 照样能跑，
 * 只是永远「不知道自己有哪些技能」——装配层面的断言完全看不出来。
 *
 * <p>因此本类走真链路：真 {@link FileSystemSkillRegistry}（扫真目录）+ 真
 * {@link SkillsAgentHook} + 真 {@link ReactAgent} 图，模型换成录制型
 * {@link RecordingChatModel}，直接断言模型那一侧<b>实际收到</b>的东西：
 * <ol>
 *   <li>system prompt 被增强，含技能名与描述；</li>
 *   <li>{@code read_skill} 工具作为 tool callback 出现在模型请求选项里
 *       （模型因此才有能力去读技能正文）。</li>
 * </ol>
 * 二者缺一即说明 hook 只是「挂着」而没起作用。
 */
class SkillsHookRuntimeTest {

    private static final String SKILL_NAME = "get-weather";
    /** get-weather/SKILL.md 的 frontmatter 描述，用于证明清单里带的是真内容而不是占位 */
    private static final String SKILL_DESCRIPTION_KEYWORD = "天气";
    private static final String FINAL_ANSWER = "已按技能流程回答";

    @Test
    void skillsHookEnhancesSystemPromptAndExposesReadSkillToolAtRuntime() throws Exception {
        Path skillBase = locateSkillBase();
        SkillsAgentHook skillsHook = SkillsAgentHook.builder()
                .skillRegistry(FileSystemSkillRegistry.builder()
                        .userSkillsDirectory(skillBase.toString())
                        .build())
                .build();
        assertTrue(skillsHook.hasSkill(SKILL_NAME),
                "前置：技能目录必须能扫到 " + SKILL_NAME + "，扫不到则本用例退化为空断言。目录=" + skillBase);
        assertEquals(1, skillsHook.getTools().size(),
                "SkillsAgentHook 必须向 Agent 贡献 read_skill 工具");

        RecordingChatModel model = new RecordingChatModel();
        ReactAgent agent = ReactAgent.builder()
                .name("skills-runtime-agent")
                .systemPrompt("你是企业知识库助手。")
                .model(model)
                .tools(List.of(echoTool()))
                .hooks(List.of(skillsHook))
                .saver(new MemorySaver())
                .enableLogging(false)
                .build();

        AssistantMessage answer = agent.call("杭州现在天气怎么样");
        assertNotNull(answer, "真图必须返回消息");
        assertTrue(String.valueOf(answer.getText()).contains(FINAL_ANSWER),
                "前置：模型必须真的被调用过一轮，实际=" + answer.getText());

        Prompt sent = model.prompts.get(0);
        assertNotNull(sent, "模型一次都没被调用，说明链路根本没跑起来");

        String systemText = sent.getInstructions().stream()
                .filter(m -> m instanceof org.springframework.ai.chat.messages.SystemMessage)
                .map(Message::getText)
                .collect(Collectors.joining("\n"));
        assertTrue(systemText.contains(SKILL_NAME),
                "🔴 §7-13：技能清单没进 system prompt，模型无从知道有哪些技能。实际 system=" + systemText);
        assertTrue(systemText.contains(SKILL_DESCRIPTION_KEYWORD),
                "🔴 §7-13：system prompt 里的技能条目缺描述，等于只给了名字。实际 system=" + systemText);
        assertTrue(systemText.contains("你是企业知识库助手。"),
                "🔴 §7-13：技能增强必须追加在业务 system prompt 之后，不能整体替换掉它");

        List<String> toolNames = toolNamesOf(sent);
        assertTrue(toolNames.contains("read_skill"),
                "🔴 §7-13：read_skill 没作为工具回调注入模型请求，技能正文永远读不到。实际工具=" + toolNames);
        assertTrue(toolNames.contains("echo"),
                "§7-13：技能工具注入不得挤掉业务工具。实际工具=" + toolNames);
    }

    /**
     * 技能被 {@code read_skill} 读取后，该技能绑定的工具必须<b>动态</b>出现在后续模型请求里。
     *
     * <p>这是 skillsHook 的另一半能力：技能清单只是「目录」，真正的工具要等模型读了技能才放行。
     * 若框架没把 hook 的 {@code groupedTools} 接到 {@code SkillsInterceptor}，模型读完技能
     * 依然调不到工具，整条技能链路停在第二步。
     */
    @Test
    void readSkillCallUnlocksSkillBoundToolsForNextModelTurn() throws Exception {
        SkillsAgentHook skillsHook = SkillsAgentHook.builder()
                .skillRegistry(FileSystemSkillRegistry.builder()
                        .userSkillsDirectory(locateSkillBase().toString())
                        .build())
                .groupedTools(java.util.Map.of(SKILL_NAME, List.of(fetchUrlTool())))
                .build();

        RecordingChatModel model = new RecordingChatModel();
        model.enqueue(toolCallResponse("call-read-skill", "read_skill",
                "{\"skill_name\":\"" + SKILL_NAME + "\"}"));
        ReactAgent agent = ReactAgent.builder()
                .name("skills-runtime-agent-grouped")
                .systemPrompt("你是企业知识库助手。")
                .model(model)
                .tools(List.of(echoTool()))
                .hooks(List.of(skillsHook))
                .saver(new MemorySaver())
                .enableLogging(false)
                .build();

        agent.call("杭州现在天气怎么样");

        assertTrue(model.prompts.size() >= 2,
                "前置：read_skill 之后必须再有一轮模型调用，实际轮数=" + model.prompts.size());
        List<String> secondTurnTools = toolNamesOf(model.prompts.get(model.prompts.size() - 1));
        assertTrue(secondTurnTools.contains("fetch_url"),
                "🔴 §7-13：读完技能后技能绑定工具没进模型请求，技能链路走不完。实际工具=" + secondTurnTools);
        assertTrue(secondTurnTools.contains("echo"),
                "§7-13：动态注入不得覆盖业务工具。实际工具=" + secondTurnTools);
    }

    private static ChatResponse toolCallResponse(String id, String name, String arguments) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments)))
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    /** 冒充技能里声明的外部工具（get-weather 技能正文要求用 fetch_url 访问 wttr.in）。 */
    private static ToolCallback fetchUrlTool() {
        return namedTool("fetch_url", "抓取指定 URL 的内容");
    }

    /**
     * 模型收到的工具名：框架把 hook 工具与动态工具统一写进
     * {@link ToolCallingChatOptions#getToolCallbacks()}，因此必须从 options 取，
     * 光看消息文本会漏判。
     */
    private static List<String> toolNamesOf(Prompt prompt) {
        ChatOptions options = prompt.getOptions();
        if (options instanceof ToolCallingChatOptions toolOptions && toolOptions.getToolCallbacks() != null) {
            return toolOptions.getToolCallbacks().stream()
                    .map(callback -> callback.getToolDefinition().name())
                    .toList();
        }
        return List.of();
    }

    /**
     * 定位技能根目录：测试工作目录是 {@code company-rag-agent}，仓库根在上一级；
     * 从当前目录向上找，避免写死绝对路径。
     */
    private static Path locateSkillBase() {
        Path cursor = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 4 && cursor != null; depth++, cursor = cursor.getParent()) {
            Path candidate = cursor.resolve("agent_skills");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 agent_skills 目录，无法验证 skillsHook 运行期行为");
    }

    private static ToolCallback echoTool() {
        return namedTool("echo", "回显文本");
    }

    private static ToolCallback namedTool(String name, String description) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder()
                        .name(name)
                        .description(description)
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                return toolInput;
            }
        };
    }

    /** 录制型模型：记录每一轮收到的 Prompt，队首脚本用尽后返回固定答案让 ReAct 循环收敛。 */
    static final class RecordingChatModel implements ChatModel {

        final List<Prompt> prompts = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.ConcurrentLinkedDeque<ChatResponse> script =
                new java.util.concurrent.ConcurrentLinkedDeque<>();

        void enqueue(ChatResponse response) {
            script.addLast(response);
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            ChatResponse next = script.pollFirst();
            return next != null ? next
                    : new ChatResponse(List.of(new Generation(new AssistantMessage(FINAL_ANSWER))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ChatOptions.builder().model("skills-runtime-model").build();
        }
    }
}
