package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.Hook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A 组运行时探针（spec §8 的 P1/P2a/P2b/P2c/P3′/P4′/P5′/P7′）。
 *
 * <p>与 {@link GraphCoreApiProbeTest} 的分工：那个类只做反射签名断言，本类跑真实图，
 * 用脚本化 {@link ChatModel} 驱动「模型产出 tool_call → HITL 挂起」链路，测框架的运行时行为。
 *
 * <p>依赖：{@code spring-ai-alibaba-agent-framework}（test scope）提供
 * {@code HumanInTheLoopHook}/{@code SkillsAgentHook}，{@code graph-core} 提供图与 saver。
 */
class AgentFrameworkHooksProbeTest {

    private static final String TOOL_NAME = "echo";

    private static final String TOOL_ARGS = "{\"text\":\"hi\"}";

    /** P2a′ 的答案全文：用于断言末轮 AGENT_MODEL_FINISHED 帧确实携带整段回答。 */
    private static final String FINAL_ANSWER = "最终回答：审批流程已完成";

    /** 执行 ID 键：首次链路由 stateCreate 注入，续跑走 streamFromInitialNode 不会自动注入。 */
    private static final String EXECUTION_ID_KEY = GraphLifecycleListener.EXECUTION_ID_KEY;

    @Test
    void p1_interruptionMetadataIsStreamElement() {
        Suspension s = suspend("p1-thread");

        boolean hasInterruption = s.frames().stream().anyMatch(InterruptionMetadata.class::isInstance);
        NodeOutput last = s.frames().isEmpty() ? null : s.frames().get(s.frames().size() - 1);
        System.out.println("[P1] frames=" + s.frames().size()
                + " interruptionFrame=" + hasInterruption
                + " lastType=" + (last == null ? "null" : last.getClass().getName()));
        System.out.println("[P1] checkpointPresent=" + s.saver().get(s.rc()).isPresent()
                + " modelCalls=" + s.model().callCount());

        assertTrue(hasInterruption,
                "P1：InterruptionMetadata 必须作为流元素产出，否则直接回退方案 A（spec :126/:442）");
    }

    @Test
    void p2a_modelFinishedFrameBeforeSuspension() {
        Suspension s = suspend("p2a-thread");

        List<NodeOutput> modelFinished = s.frames().stream()
                .filter(f -> f instanceof StreamingOutput<?> so
                        && so.getOutputType() == OutputType.AGENT_MODEL_FINISHED)
                .toList();
        String roundText = modelFinished.isEmpty()
                ? null : ((StreamingOutput<?>) modelFinished.get(0)).message().getText();
        System.out.println("[P2a] AGENT_MODEL_FINISHED 帧数=" + modelFinished.size()
                + " roundFinishedText=" + roundText);

        // 该帧是前端工具卡转「待审批」与落库整轮全文的唯一来源，缺失即需改前端状态机
        assertFalse(modelFinished.isEmpty(), "P2a：挂起前必须已产出 AGENT_MODEL_FINISHED 帧");
    }

    /**
     * P2a′（本探针新增，复核 spec §12 H3）：P2a 只观测到「挂起前的工具轮」帧，其文本为空属正常；
     * 真正决定落库兜底是否可用的是**末轮答案帧**是否携带全文。
     *
     * <p>跑一条不挂起的完整链路（工具轮 → 答案轮），逐帧打印文本，确认：
     * 工具轮 {@code AGENT_MODEL_FINISHED} 文本为空（不污染答案），答案轮非空（可作兜底）。
     */
    @Test
    void p2aPrime_finalRoundFinishedFrameCarriesAnswer() {
        ScriptedChatModel model = new ScriptedChatModel();
        model.enqueue(toolCallResponse("call-1", TOOL_NAME, TOOL_ARGS));
        model.enqueue(textResponse(FINAL_ANSWER));
        ReactAgent agent = buildAgent(model, new MemorySaver(), List.of(), List.of(echoTool(new AtomicInteger())));
        CompiledGraph graph = agent.getAndCompileGraph();

        List<NodeOutput> frames = graph
                .stream(Map.of("messages", List.of(new UserMessage("hi"))),
                        RunnableConfig.builder().threadId("p2a-prime-thread").build())
                .collectList()
                .block(Duration.ofSeconds(20));
        assertNotNull(frames, "P2a′：完整链路必须跑完");

        List<String> roundTexts = frames.stream()
                .filter(f -> f instanceof StreamingOutput<?> so
                        && so.getOutputType() == OutputType.AGENT_MODEL_FINISHED)
                .map(f -> ((StreamingOutput<?>) f).message().getText())
                .toList();
        System.out.println("[P2a'] 各轮 AGENT_MODEL_FINISHED 文本=" + roundTexts);

        assertTrue(roundTexts.size() >= 2, "P2a′：工具轮与答案轮应各产出一帧，实际=" + roundTexts);
        assertTrue(roundTexts.get(roundTexts.size() - 1) != null
                        && !roundTexts.get(roundTexts.size() - 1).isBlank(),
                "P2a′：末轮答案帧必须携带全文，否则 buildResult 的兜底恒失效，实际=" + roundTexts);
        assertEquals(FINAL_ANSWER, roundTexts.get(roundTexts.size() - 1),
                "P2a′：末轮帧文本应等于模型给出的答案全文");
    }

    @Test
    void p2b_hookOrderComparable() {
        SkillsAgentHook skillsHook = SkillsAgentHook.builder()
                .skillRegistry(FileSystemSkillRegistry.builder()
                        .userSkillsDirectory("agent_skills")
                        .autoLoad(false)
                        .build())
                .build();
        HumanInTheLoopHook hitlHook = hitlHook(TOOL_NAME);

        int skillsOrder = skillsHook.getOrder();
        int hitlOrder = hitlHook.getOrder();
        // 真正的排序主键是 HookPosition（由 @HookPositions 注解决定），getOrder() 只在同 position 内生效
        List<String> skillsPositions = Arrays.stream(skillsHook.getHookPositions()).map(Enum::name).toList();
        List<String> hitlPositions = Arrays.stream(hitlHook.getHookPositions()).map(Enum::name).toList();
        System.out.println("[P2b] SkillsAgentHook.getOrder()=" + skillsOrder + " positions=" + skillsPositions
                + " | HumanInTheLoopHook.getOrder()=" + hitlOrder + " positions=" + hitlPositions);

        // getOrder() 平序（同为 AgentHook/ModelHook 继承的常量 0）→ 不能靠 order 值定序，
        // 但两者 position 不同，框架按 position 分组，顺序由此确定，与 hooks List 下标无关
        assertTrue(skillsOrder >= 0 && hitlOrder >= 0, "P2b：两个 hook 的 getOrder() 必须可比较");
        assertEquals(0, skillsOrder, "P2b：getOrder() 平序为 0 是框架现状，若变化需重新评估定序假设");
        assertEquals(0, hitlOrder, "P2b：getOrder() 平序为 0 是框架现状，若变化需重新评估定序假设");
        assertEquals(List.of("BEFORE_AGENT"), skillsPositions,
                "P2b：技能注入须在 agent 前执行，否则工具清单未就绪");
        assertEquals(List.of("AFTER_MODEL"), hitlPositions,
                "P2b：HITL 须在模型轮后执行，否则拿不到 tool_calls");
        assertNotEquals(skillsPositions, hitlPositions,
                "P2b：两者 position 必须不同——getOrder() 平序时 position 是唯一定序依据");
        assertNotNull(hitlHook.getName(), "P2b：HITL hook 必须有稳定名字用于图节点命名");
    }

    @Test
    void p2c_rejectedFeedbackWhetherToolExecuted() {
        // 两次续跑必须各自从「原始挂起现场」出发：saver 会写入续跑后的新 checkpoint，
        // 复用同一现场会让第二次读到已被第一次改写的 state，结论失真
        Suspension appendCase = suspend("p2c-append-thread");
        int executedWithAppend = resumeAndCountToolHits(appendCase, rejectedFeedback(appendCase.im()), false);
        System.out.println("[P2c] APPEND 策略下 REJECTED 后工具执行次数=" + executedWithAppend);

        Suspension replaceCase = suspend("p2c-replace-thread");
        String replaceOutcome;
        try {
            replaceOutcome = "ok, toolHits="
                    + resumeAndCountToolHits(replaceCase, rejectedFeedback(replaceCase.im()), true);
        } catch (RuntimeException e) {
            replaceOutcome = "FAILED: " + rootCause(e);
        }
        System.out.println("[P2c] REPLACE 策略下续跑结果=" + replaceOutcome);

        assertEquals(0, executedWithAppend,
                "P2c：REJECTED 反馈下工具不得执行；若为 1 则 §7-3 口径须改为「被调用但短路」");
    }

    /** 在同一挂起现场上续跑并返回工具执行次数；每次续跑前重置计数器。 */
    private int resumeAndCountToolHits(Suspension s, InterruptionMetadata feedback, boolean replaceAppend) {
        s.toolHits().set(0);
        OverAllState state = rebuildState(s.graph(), s.saver().get(s.rc()).orElseThrow(), replaceAppend);
        RunnableConfig resumeConfig = RunnableConfig.builder(s.rc()).addHumanFeedback(feedback).build();
        s.graph().streamFromInitialNode(state, resumeConfig)
                .collectList()
                .block(Duration.ofSeconds(20));
        return s.toolHits().get();
    }

    private InterruptionMetadata rejectedFeedback(InterruptionMetadata im) {
        return InterruptionMetadata.builder(im.node(), im.state())
                .addToolFeedback(InterruptionMetadata.ToolFeedback.builder()
                        .id("call-1")
                        .name(TOOL_NAME)
                        .arguments(TOOL_ARGS)
                        .result(InterruptionMetadata.ToolFeedback.FeedbackResult.REJECTED)
                        .build())
                .build();
    }

    @Test
    void p3prime_resumePreconditionsAndResumeFlagBan() {
        Suspension s = suspend("p3-thread");

        // ① saver.get(rc) 非空：续跑能读到挂起前的 checkpoint
        boolean checkpointPresent = s.saver().get(s.rc()).isPresent();

        // ② im 覆盖全部需审批 tool_call：漏一个框架就会重新挂起，审批永远结束不了
        int toolCallCount = s.im().toolFeedbacks().size();

        // ③ .resume() 只写 "placeholder" 字符串，HITL 的 instanceof 校验必然抛 IllegalArgumentException
        RunnableConfig resumeFlag = RunnableConfig.builder(s.rc()).resume().build();
        String hitlOutcome;
        try {
            s.graph().streamFromInitialNode(rebuildState(s.graph(), s.saver().get(s.rc()).orElseThrow(), false),
                            resumeFlag)
                    .collectList().block(Duration.ofSeconds(20));
            hitlOutcome = "NO_THROW";
        } catch (RuntimeException e) {
            hitlOutcome = rootCause(e);
        }
        System.out.println("[P3'] checkpointPresent=" + checkpointPresent
                + " toolFeedbacks=" + toolCallCount
                + " resumeFlagOutcome=" + hitlOutcome);

        assertTrue(checkpointPresent, "P3′①：挂起后 saver.get(rc) 必须非空");
        assertTrue(toolCallCount > 0, "P3′②：InterruptionMetadata 必须携带至少一个 ToolFeedback");
        assertTrue(hitlOutcome.contains("IllegalArgumentException"),
                "P3′③：.resume() 在 HITL 必须抛 IllegalArgumentException，实际=" + hitlOutcome);
    }

    /**
     * P3″（缺口 G-1）：workflow <b>普通门</b>节点用 {@code .resume()} 续跑<b>不得抛</b>。
     *
     * <p>P3′③ 只证明了前半条——HITL 场景 {@code .resume()} 写入的 {@code "placeholder"} 字符串
     * 过不了 {@code instanceof InterruptionMetadata} 校验，必抛 {@code IllegalArgumentException}。
     * 该禁令<b>只适用于 HITL</b>：{@code WorkflowInstanceService.resume} 走的正是
     * 「{@code RunnableConfig.resume()} + {@code addStateUpdate} + {@code invokeAndGetOutput}」，
     * 若把禁令过度泛化成「全项目禁用 {@code .resume()}」，workflow 侧续跑会被误改坏。
     * 本探针把另一半钉死：普通门（{@code interruptBefore} 命中的普通节点，无 HITL hook）
     * 用同一个 {@code .resume()} 必须正常跑完。
     */
    @Test
    void p3doublePrime_workflowPlainGateResumeFlagDoesNotThrow() throws Exception {
        MemorySaver saver = new MemorySaver();
        AtomicInteger gateHits = new AtomicInteger();
        StateGraph stateGraph = new StateGraph(() -> new LinkedHashMap<String, KeyStrategy>(
                Map.of("input", KeyStrategy.REPLACE, "gatePassed", KeyStrategy.REPLACE)));
        stateGraph.addNode("prepare", probeNode("prepare",
                state -> Map.of("input", "raw")).asAsync());
        stateGraph.addNode("gate", probeNode("gate", state -> {
            gateHits.incrementAndGet();
            return Map.of("gatePassed", Boolean.TRUE);
        }).asAsync());
        stateGraph.addEdge(StateGraph.START, "prepare");
        stateGraph.addEdge("prepare", "gate");
        stateGraph.addEdge("gate", StateGraph.END);

        CompiledGraph graph = stateGraph.compile(CompileConfig.builder()
                .interruptBefore("gate")
                .saverConfig(SaverConfig.builder().register(saver).build())
                .build());

        RunnableConfig rc = RunnableConfig.builder().threadId("p3d-plain-gate").build();
        List<NodeOutput> first = graph.stream(Map.of("input", "raw"), rc)
                .collectList().block(Duration.ofSeconds(20));
        assertNotNull(first, "P3″前置：普通门链路必须能跑到挂起");
        assertEquals(0, gateHits.get(), "P3″前置：interruptBefore 命中的门节点首轮不得执行");
        assertTrue(saver.get(rc).isPresent(), "P3″前置：挂起后必须已落 checkpoint");

        // 与 WorkflowInstanceService.resume 完全同构：.resume() + addStateUpdate，state 由 checkpoint 重建
        RunnableConfig resumeFlag = RunnableConfig.builder(rc).resume()
                .addStateUpdate(Map.of("approved", Boolean.TRUE))
                .build();
        NodeOutput resumed;
        try {
            resumed = graph.invokeAndGetOutput(rebuildState(graph, saver.get(rc).orElseThrow()), resumeFlag)
                    .orElse(null);
        } catch (RuntimeException e) {
            throw new AssertionError("P3″：workflow 普通门用 .resume() 续跑不得抛，实际=" + rootCause(e), e);
        }

        System.out.println("[P3''] gateHits=" + gateHits.get()
                + " resumedOutputType=" + (resumed == null ? "null" : resumed.getClass().getName()));
        assertEquals(1, gateHits.get(),
                "P3″：续跑必须真正跨过门执行节点一次，否则「不抛」只是空转");
        assertFalse(resumed instanceof InterruptionMetadata,
                "P3″：续跑不得再次挂起在同一个门上，实际=" + resumed);
        assertEquals(Boolean.TRUE, saver.get(rc).orElseThrow().getState().get("gatePassed"),
                "P3″：门节点的写入必须落回 checkpoint，否则续跑结果没生效");
    }

    /** 普通图节点夹具：复用项目 {@link NodeAction}（与生产编译路径 {@code a.asAsync()} 同构）。 */
    private static NodeAction probeNode(String nodeId,
                                        java.util.function.Function<OverAllState, Map<String, Object>> body) {
        return new NodeAction() {
            @Override
            public String nodeId() {
                return nodeId;
            }

            @Override
            public Map<String, Object> apply(OverAllState state) {
                return body.apply(state);
            }
        };
    }

    @Test
    void p4prime_streamFromInitialNodePreservesState() {
        // 三条候选路径必须各自独立挂起：saver 按 threadId 累积 checkpoint，
        // 共用现场会让后一条读到前一条续跑后的 state，messages 条数结论失真
        List<String> outcomes = new ArrayList<>();
        outcomes.add(probeStreamPath("(a)stream(空Map,rc)", 3, (s, cp) ->
                s.graph().stream(Map.of(), s.rc()).collectList().block(Duration.ofSeconds(20))));
        outcomes.add(probeStreamPath("(b)stream(cp.getState(),rc)", 5, (s, cp) ->
                s.graph().stream(cp.getState(), s.rc()).collectList().block(Duration.ofSeconds(20))));
        outcomes.add(probeStreamPath("(c)streamFromInitialNode(自建state,rc)", 7, (s, cp) ->
                s.graph().streamFromInitialNode(rebuildState(s.graph(), cp, false), s.rc())
                        .collectList().block(Duration.ofSeconds(20))));

        // ④ REPLACE 策略下逐键比对：确认没有 AppendStrategy 键被二次追加（消息翻倍）
        Suspension replaceCase = suspend("p4-replace-thread");
        Checkpoint replaceCp = replaceCase.saver().get(replaceCase.rc()).orElseThrow();
        int before = messagesSize(rebuildState(replaceCase.graph(), replaceCp, false));
        OverAllState replaced = rebuildState(replaceCase.graph(), replaceCp, true);
        Map<String, Integer> appendDoubling = new LinkedHashMap<>();
        replaceCase.graph().getKeyStrategyMap().forEach((key, strategy) -> {
            if (strategy instanceof AppendStrategy) {
                appendDoubling.put(key, messagesSize(replaced) - before);
            }
        });
        System.out.println("[P4'] outcomes=" + outcomes + " appendKeysDelta=" + appendDoubling);

        assertTrue(outcomes.stream().noneMatch(o -> o.contains("FAILED")),
                "P4′：三条续跑路径均不得抛异常，实际=" + outcomes);
        assertTrue(appendDoubling.values().stream().allMatch(d -> d == 0),
                "P4′④：REPLACE 策略下 AppendStrategy 键不得二次追加，实际=" + appendDoubling);
    }

    /** 一条续跑路径的上下文：独立挂起现场 + 其 checkpoint。 */
    private interface ResumePath {
        List<NodeOutput> run(Suspension suspension, Checkpoint checkpoint);
    }

    /**
     * 跑一条续跑路径并汇总结果。
     *
     * <p>摘要同时给出 {@code messages} 条数：路径 (a) 空 Map 会让 {@code input()} 丢历史，
     * 路径 (b)/(c) 若策略未覆盖为 REPLACE 则历史翻倍，两者都是 spec §5.4.4 要排除的。
     */
    private String probeStreamPath(String label, int threadSeq, ResumePath path) {
        Suspension s = suspend("p4-path-" + threadSeq);
        Checkpoint cp = s.saver().get(s.rc()).orElseThrow();
        int before = messagesSize(rebuildState(s.graph(), cp, false));
        try {
            List<NodeOutput> frames = path.run(s, cp);
            int after = frames == null || frames.isEmpty() ? -1 : messagesSize(lastState(frames));
            return label + "=ok, frames=" + (frames == null ? 0 : frames.size())
                    + ", before=" + before + ", after=" + after;
        } catch (RuntimeException e) {
            return label + "=FAILED: " + rootCause(e);
        }
    }

    /** 从末帧取 state，用于比较续跑后 messages 条数。 */
    private static OverAllState lastState(List<NodeOutput> frames) {
        return frames.get(frames.size() - 1).state();
    }

    @Test
    void p5prime_saverHooksSeeTenantContext() {
        TenantContext.setTenantId(7L);
        TenantContext.setSchema("tenant_7");
        TenantContext.setTenantCode("t7");
        TenantContextSnapshot snapshot = TenantContextSnapshot.captureNow();
        TenantContext.clear();
        try {
            TenantAwareMemorySaver saver = new TenantAwareMemorySaver();
            ScriptedChatModel model = new ScriptedChatModel();
            model.enqueue(toolCallResponse("call-1", TOOL_NAME, TOOL_ARGS));
            ReactAgent agent = buildAgent(model, saver, List.of(hitlHook(TOOL_NAME)),
                    List.of(echoTool(new AtomicInteger())));
            CompiledGraph graph = agent.getAndCompileGraph();
            // 快照只走 metadata：框架调度线程没有请求线程的 ThreadLocal，这是唯一通道
            RunnableConfig rc = RunnableConfig.builder()
                    .threadId("p5-thread")
                    .addMetadata(TenantContextSnapshot.METADATA_KEY, snapshot)
                    .build();
            graph.stream(Map.of("messages", List.of(new UserMessage("hi"))), rc)
                    .collectList().block(Duration.ofSeconds(20));

            System.out.println("[P5'] hookCalls=" + saver.calls);
            assertFalse(saver.calls.isEmpty(), "P5′：saver 钩子必须被调用，否则租户上下文无从注入");
            assertTrue(saver.calls.stream().allMatch(c -> c.contains("tenantId=7")),
                    "P5′：四个钩子从 metadata 取快照并 apply() 后必须读到租户上下文，实际=" + saver.calls);
            assertTrue(saver.hookNames().containsAll(
                            List.of("insertedCheckpoint", "loadedCheckpoints")),
                    "P5′：写路径与读路径钩子都必须触发，实际=" + saver.hookNames());
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void p7prime_graphExecutionIdReuseOrRegenerate() {
        Suspension s = suspend("p7-thread");
        Checkpoint checkpoint = s.saver().get(s.rc()).orElseThrow();
        Object before = checkpoint.getState().get(EXECUTION_ID_KEY);

        OverAllState rebuilt = rebuildState(s.graph(), checkpoint, false);
        boolean injectedByRebuild = rebuilt.value(EXECUTION_ID_KEY).isPresent();
        s.graph().streamFromInitialNode(rebuilt, s.rc())
                .collectList().block(Duration.ofSeconds(20));
        Object after = s.saver().get(s.rc()).map(c -> c.getState().get(EXECUTION_ID_KEY)).orElse(null);

        System.out.println("[P7'] 挂起前=" + before + " 续跑后=" + after
                + " injectedByRebuild=" + injectedByRebuild
                + " same=" + java.util.Objects.equals(before, after));

        assertFalse(injectedByRebuild,
                "P7′：streamFromInitialNode 不经 stateCreate，不应由重建 state 注入执行 ID");
        // §7-30 双向断言：只断相等时，before/after 同为 null 会恒过，既抓不到「观测键丢失」
        // （GraphObservationLifecycleListener 静默跳过、指标无产出），也区分不了两种实现
        assertNotNull(before, "§7-30①：挂起前 checkpoint 内必须已有执行 ID");
        assertNotNull(after, "§7-30①：续跑后 state 内该键必须非空，否则观测与指标静默无产出");
        assertEquals(before, after, "§7-30②：续跑必须复用挂起前的执行 ID，不得新生成");
    }

    /**
     * P4″（本探针新增，非 spec 原条目）：在**真实续跑语义**（带 human feedback）下比较
     * 「空 Map 续跑」与「自建 state + REPLACE 续跑」两条路径，为 spec §5.4.4 定口径。
     *
     * <p>背景：P2c 实证「强制 AppendStrategy → REPLACE」会让 HITL 写入的
     * {@code RemoveByHash} 标记无法被消费，残留进 messages 后由
     * {@code ReactAgent.makeModelToTools} 强转 {@code Message} 抛 ClassCastException。
     */
    @Test
    void p4doublePrime_resumeWithFeedbackPathComparison() {
        String emptyInput = resumeWithFeedbackOutcome("p4d-empty", false);
        String rebuiltState = resumeWithFeedbackOutcome("p4d-rebuild", true);
        System.out.println("[P4''] 空Map续跑=" + emptyInput);
        System.out.println("[P4''] 自建state+REPLACE续跑=" + rebuiltState);

        assertTrue(emptyInput.startsWith("ok"),
                "P4″：带 feedback 的空 Map 续跑必须可用，否则 §5.4.4 无替代路径，实际=" + emptyInput);
    }

    /** 带 REJECTED feedback 续跑一次，返回「状态 + 前后 messages 条数 + 工具执行次数」。 */
    private String resumeWithFeedbackOutcome(String threadId, boolean rebuild) {
        Suspension s = suspend(threadId);
        Checkpoint cp = s.saver().get(s.rc()).orElseThrow();
        int before = messagesSize(rebuildState(s.graph(), cp, false));
        s.toolHits().set(0);
        RunnableConfig resumeConfig = RunnableConfig.builder(s.rc())
                .addHumanFeedback(rejectedFeedback(s.im()))
                .build();
        try {
            List<NodeOutput> frames = rebuild
                    ? s.graph().streamFromInitialNode(rebuildState(s.graph(), cp, true), resumeConfig)
                            .collectList().block(Duration.ofSeconds(20))
                    : s.graph().stream(Map.of(), resumeConfig).collectList().block(Duration.ofSeconds(20));
            int after = frames == null || frames.isEmpty() ? -1 : messagesSize(lastState(frames));
            return "ok, before=" + before + ", after=" + after + ", toolHits=" + s.toolHits().get();
        } catch (RuntimeException e) {
            return "FAILED: " + rootCause(e);
        }
    }

    /**
     * P4‴（本探针新增）：验证「保留 APPEND + 空基座 input(cp.getState())」是否真的会翻倍。
     *
     * <p>spec §2.3-7 / §5.4.4 断言「messages 用 AppendStrategy 会让 checkpoint 历史二次 append」，
     * 但若重建 state 是全新的空 {@code OverAllState}，append 的基座为空，理论上不会翻倍。
     * 本探针直接比对条数与内容，为 spec 定口径。
     */
    @Test
    void p4triplePrime_appendStrategyDoublingCheck() {
        Suspension s = suspend("p4t-thread");
        Checkpoint cp = s.saver().get(s.rc()).orElseThrow();
        List<?> checkpointMessages = (List<?>) cp.getState().get("messages");

        OverAllState appendState = rebuildState(s.graph(), cp, false);
        List<?> rebuiltMessages = (List<?>) appendState.value("messages").orElseThrow();

        System.out.println("[P4'''] checkpointMessages=" + checkpointMessages.size()
                + " rebuiltAfterInput=" + rebuiltMessages.size()
                + " identical=" + checkpointMessages.equals(rebuiltMessages));

        assertEquals(checkpointMessages.size(), rebuiltMessages.size(),
                "P4‴：空基座 + APPEND 不应让 checkpoint 历史翻倍");
        assertEquals(checkpointMessages, rebuiltMessages,
                "P4‴：重建后的 messages 必须与 checkpoint 内容完全一致（顺序与元素相同）");
    }

    private static String rootCause(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getClass().getName() + ": " + cur.getMessage();
    }

    // ---------------- 共享夹具 ----------------

    /** 一次挂起现场：图、配置、挂起帧、挂起前 messages 条数、工具执行计数器。 */
    private record Suspension(ReactAgent agent, CompiledGraph graph, MemorySaver saver,
                              RunnableConfig rc, List<NodeOutput> frames, InterruptionMetadata im,
                              ScriptedChatModel model, AtomicInteger toolHits) {

        /** 以挂起前 checkpoint 重建可续跑 state（P4′ 主验路径）。 */
        OverAllState resumeState() {
            return rebuildState(graph, saver.get(rc).orElseThrow());
        }

        int messagesSizeBefore() {
            return messagesSize(rebuildState(graph, saver.get(rc).orElseThrow()));
        }
    }

    /** 跑到 HITL 挂起为止，返回完整现场。 */
    private Suspension suspend(String threadId) {
        MemorySaver saver = new MemorySaver();
        ScriptedChatModel model = new ScriptedChatModel();
        model.enqueue(toolCallResponse("call-1", TOOL_NAME, TOOL_ARGS));
        model.enqueue(textResponse("已完成"));
        AtomicInteger hits = new AtomicInteger();
        ReactAgent agent = buildAgent(model, saver, List.of(hitlHook(TOOL_NAME)), List.of(echoTool(hits)));
        CompiledGraph graph = agent.getAndCompileGraph();

        RunnableConfig rc = RunnableConfig.builder().threadId(threadId).build();
        List<NodeOutput> frames = graph.stream(Map.of("messages", List.of(new UserMessage("hi"))), rc)
                .collectList()
                .block(Duration.ofSeconds(20));
        assertNotNull(frames, "探针链路必须能跑完（挂起即终止流）");
        InterruptionMetadata im = frames.stream()
                .filter(InterruptionMetadata.class::isInstance)
                .map(InterruptionMetadata.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("未产出 InterruptionMetadata，后续探针无从验证"));
        return new Suspension(agent, graph, saver, rc, frames, im, model, hits);
    }

    private ReactAgent buildAgent(ChatModel model, MemorySaver saver,
                                  List<Hook> hooks, List<ToolCallback> tools) {
        return ReactAgent.builder()
                .name("probe-agent")
                .model(model)
                .tools(tools)
                .hooks(hooks)
                .saver(saver)
                .enableLogging(false)
                .build();
    }

    private HumanInTheLoopHook hitlHook(String toolName) {
        return HumanInTheLoopHook.builder()
                .approvalOn(toolName, "该工具需要人工审批")
                .build();
    }

    /** 计数型 echo 工具：P2c 靠它判定「工具到底有没有被执行」。 */
    private ToolCallback echoTool(AtomicInteger hits) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder()
                        .name(TOOL_NAME)
                        .description("回显文本")
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                hits.incrementAndGet();
                return "echo:" + toolInput;
            }
        };
    }

    /** 按 checkpoint 状态重建 state：所有 AppendStrategy 键强改 ReplaceStrategy（spec §5.4.4）。 */
    static OverAllState rebuildState(CompiledGraph graph, Checkpoint checkpoint) {
        return rebuildState(graph, checkpoint, true);
    }

    /**
     * 重建 state。
     *
     * @param replaceAppend true 时把 AppendStrategy 全改为 REPLACE（防 messages 翻倍）；
     *                      false 时保留框架原策略（HITL 的 RemoveByHash 依赖 APPEND 语义）
     */
    static OverAllState rebuildState(CompiledGraph graph, Checkpoint checkpoint, boolean replaceAppend) {
        OverAllState state = new OverAllState();
        Map<String, KeyStrategy> strategies = new LinkedHashMap<>(graph.getKeyStrategyMap());
        if (replaceAppend) {
            strategies.replaceAll((k, v) -> v instanceof AppendStrategy ? KeyStrategy.REPLACE : v);
        }
        state.registerKeyAndStrategy(strategies);
        state.input(checkpoint.getState());
        return state;
    }

    static int messagesSize(OverAllState state) {
        Optional<Object> messages = state.value("messages");
        if (messages.isEmpty() || !(messages.get() instanceof List<?> list)) {
            return 0;
        }
        return list.size();
    }

    // ---------------- 脚本化模型 ----------------

    /** 按脚本顺序返回 ChatResponse；脚本耗尽后固定返回纯文本回答。 */
    static final class ScriptedChatModel implements ChatModel {

        private final ConcurrentLinkedDeque<ChatResponse> script = new ConcurrentLinkedDeque<>();

        private final AtomicInteger calls = new AtomicInteger();

        void enqueue(ChatResponse response) {
            script.addLast(response);
        }

        int callCount() {
            return calls.get();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            calls.incrementAndGet();
            ChatResponse next = script.pollFirst();
            return next != null ? next : textResponse("done");
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ChatOptions.builder().model("probe-model").build();
        }
    }

    static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    static ChatResponse toolCallResponse(String id, String name, String arguments) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments)))
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    /** 供 P4′/P7′ 复用的工具方法：把消息列表渲染成便于日志阅读的摘要。 */
    static String describeMessages(OverAllState state) {
        Optional<Object> messages = state.value("messages");
        if (messages.isEmpty() || !(messages.get() instanceof List<?> list)) {
            return "<none>";
        }
        List<String> parts = new ArrayList<>();
        for (Object item : list) {
            parts.add(item instanceof Message m ? m.getMessageType().getValue() : String.valueOf(item));
        }
        return parts.toString();
    }

    /** 记录某个钩子被调用的次数，供 P5′ 断言四个钩子逐个生效。 */
    static final class HookCalls {
        final List<String> names = new CopyOnWriteArrayList<>();

        void record(String name) {
            names.add(name);
        }
    }

    /**
     * P5′ 载体：覆写 saver 的四个 protected 钩子，各打印一次当前线程租户上下文。
     *
     * <p>这四个钩子是 graph 落 checkpoint 的唯一可扩展点（{@code get/put/list/release}
     * 均为 {@code public final}），租户上下文若要随 checkpoint 落库只能从这里注入。
     */
    static final class TenantAwareMemorySaver extends MemorySaver {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        protected LinkedList<Checkpoint> loadedCheckpoints(RunnableConfig config,
                                                           LinkedList<Checkpoint> checkpoints) throws Exception {
            record(config, "loadedCheckpoints");
            return super.loadedCheckpoints(config, checkpoints);
        }

        @Override
        protected void insertedCheckpoint(RunnableConfig config, LinkedList<Checkpoint> checkpoints,
                                          Checkpoint checkpoint) throws Exception {
            record(config, "insertedCheckpoint");
            super.insertedCheckpoint(config, checkpoints, checkpoint);
        }

        @Override
        protected void updatedCheckpoint(RunnableConfig config, LinkedList<Checkpoint> checkpoints,
                                         Checkpoint checkpoint) throws Exception {
            record(config, "updatedCheckpoint");
            super.updatedCheckpoint(config, checkpoints, checkpoint);
        }

        @Override
        protected void releasedCheckpoints(RunnableConfig config, LinkedList<Checkpoint> checkpoints,
                                           BaseCheckpointSaver.Tag tag) throws Exception {
            record(config, "releasedCheckpoints");
            super.releasedCheckpoints(config, checkpoints, tag);
        }

        private void record(RunnableConfig config, String hook) {
            // 探针要验证的正是「从 rc.metadata 取快照 → apply() → 钩子内读到租户上下文」这条链路，
            // 所以这里必须真的 apply，而不是只打印调度线程上残留的 ThreadLocal
            Object raw = config.metadata(TenantContextSnapshot.METADATA_KEY).orElse(null);
            if (raw instanceof TenantContextSnapshot snapshot) {
                snapshot.apply();
            }
            calls.add(hook + "(tenantId=" + TenantContext.getTenantId()
                    + ", schema=" + TenantContext.getSchema() + ")");
        }

        /** @return 已触发的钩子名（去掉租户上下文后缀），供断言覆盖读写两条路径 */
        List<String> hookNames() {
            return calls.stream().map(c -> c.substring(0, c.indexOf('('))).distinct().toList();
        }
    }
}