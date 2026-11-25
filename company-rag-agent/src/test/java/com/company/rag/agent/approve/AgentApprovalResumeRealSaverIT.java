package com.company.rag.agent.approve;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.company.rag.agent.checkpoint.AgentGraphStateSerializer;
import com.company.rag.agent.checkpoint.ResumeInputs;
import com.company.rag.agent.checkpoint.AgentTenantPostgresSaver;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.executor.StreamingAgentExecutor;
import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.AgentStreamEventType;
import com.company.rag.agent.stream.NodeOutputMapper;
import com.company.rag.agent.stream.TenantStreamContext;
import com.company.rag.common.constant.WorkflowDdl;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.tenant.db.TenantAwareDataSource;
import com.company.rag.tenant.interceptor.TenantSchemaInterceptor;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import com.company.rag.tenant.service.impl.TenantServiceImpl;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.testcontainers.containers.PostgreSQLContainer;
import reactor.core.publisher.Flux;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审批续跑闭环的<b>真 checkpoint 存储</b>集成测试（spec §7-2 的「接上真 saver 端到端复现」侧）。
 *
 * <p><b>与 {@code AgentApprovalResumeEndToEndTest} 的分工</b>：那个类把 saver 换成
 * {@code MemorySaver}，只能证明「挂起帧 → 决策 → 反馈重建 → 续跑」这条编排链拼得起来；
 * checkpoint 是否真的按租户 schema 落到 PG、序列化是否可用、续跑能否从库里读回挂起点，
 * 全在内存 saver 下不可观测。本类只替换一处：<b>saver 换成真
 * {@link AgentTenantPostgresSaver} + 真 {@link TenantAwareDataSource} + 真 PG 容器</b>，
 * 其余装配（真 graph + HITL hook + 真 executor + 真 approval service + 真 Mapper）与 E2E 同构。
 *
 * <p><b>本类能证明、内存 saver 证明不了的三件事</b>：
 * <ol>
 *   <li>挂起瞬间 checkpoint 真的写进了<b>当前租户 schema</b> 的 {@code graphthread}/{@code graphcheckpoint}
 *       —— 这条同时反向证明 {@code AgentTenantPostgresSaver} 覆写的 4 个钩子全部生效：
 *       只要漏包任一个，框架调度线程上缺 {@code TenantContext}，
 *       {@code TenantAwareDataSource.getConnection()} 会当场 fail-fast，本用例直接红；</li>
 *   <li>续跑读到的挂起点来自库里那份 checkpoint（{@code StreamingAgentExecutor.graphStream} 的
 *       resume 分支用 {@code saver.get(config)}，库里没有就直接抛「checkpoint 已过期或不存在」，
 *       整轮以 ERROR 收场，断言末帧 DONE 即为其反向证明）；</li>
 *   <li>审批单的落单/决策/抢占/回填全部经真 Mapper 打在真库上（条件更新与
 *       {@code ON CONFLICT} 的语义不再由内存 fake 复刻）。</li>
 * </ol>
 *
 * <p><b>身份常量刻意互不相同</b>：请求头租户 {@link #TENANT_A}、原发起人 {@link #REQUESTER_USER}、
 * 审批操作人 {@link #APPROVER_USER} 取不同值，防止「恰好同值蒙对」把身份串扰读成通过。
 *
 * <p><b>DDL 不另抄</b>：审批单表用反射从生产唯一来源 {@code TenantServiceImpl.buildCreateTableSql}
 * 切出；checkpoint 表用生产唯一来源 {@link WorkflowDdl#build}（应用身份对租户 schema 无 CREATE 权限，
 * 必须由 superuser 预建，这正是 {@code AgentFactory.createTenantSaver()} 里
 * {@code createTables(false)} 的前提）。
 */
@Tag("integration-test")
class AgentApprovalResumeRealSaverIT {

    private static final String SCHEMA_A = "tenant_appr_saver_it";
    /** 必须与 policy 的 TO 子句角色名逐字一致（TenantServiceImpl / WorkflowDdl 硬编码） */
    private static final String APP_ROLE = "company_rag_app";
    private static final String APP_PASSWORD = "***";
    private static final Long TENANT_A = 1001L;
    private static final Long REQUESTER_USER = 42L;
    private static final Long APPROVER_USER = 77L;
    private static final String SESSION_ID = "sess-real-saver";
    private static final String QUERY = "帮我把 3 号服务发布到生产";
    private static final String TOOL_NAME = "deployService";
    private static final String FINAL_ANSWER = "发布已完成";

    /** policy 表达式依赖的辅助函数，取自 sql/init.sql（生产由 init.sql 建在 public） */
    private static final String CURRENT_TENANT_ID_FN = """
            CREATE OR REPLACE FUNCTION public.current_tenant_id() RETURNS BIGINT AS $$
            BEGIN
                RETURN COALESCE(current_setting('app.tenant_id', true)::BIGINT, 0);
            END;
            $$ LANGUAGE plpgsql STABLE
            """;

    static PostgreSQLContainer<?> pg;
    /** superuser：建 schema / 角色 / DDL / 断言查询（会绕过 RLS，故不用于被测 Mapper） */
    static HikariDataSource superDs;
    /** 非特权应用身份：与生产连接身份一致，checkpoint 与审批单都写到这里 */
    static HikariDataSource appDs;
    static SqlSessionFactory sessionFactory;
    /** 真租户 saver，装配范式对齐 {@code AgentFactory.createTenantSaver()} */
    static AgentTenantPostgresSaver saver;

    /**
     * tool_call_id 的全局序号：唯一索引是 {@code (tenant_id, tool_call_id)}，
     * 容器与库在整个类内复用，若两个用例共用同一个 tool_call_id，第二个用例的落单会被
     * {@code ON CONFLICT DO NOTHING} 静默跳过并回查到上一个用例的旧单，thread_id 对不上。
     */
    private static final java.util.concurrent.atomic.AtomicLong CALL_SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    private static String newCallId() {
        return "call-real-" + CALL_SEQ.incrementAndGet();
    }

    private ScriptedChatModel model;
    private AtomicInteger toolHits;
    private List<String> toolInputs;
    private ExecutorService pool;
    private ToolApprovalService approvalService;
    private StreamingAgentExecutor executor;
    private AgentApprovalResumeService resumeService;

    // ---------------- §7-2 真 saver：挂起 → 批准 → 续跑 ----------------

    @Test
    void suspensionLandsCheckpointInTenantSchemaAndResumeRunsFromIt() throws Exception {
        String threadId = newThreadId();
        long checkpointsBefore = checkpointCount(threadId);
        assertEquals(0L, checkpointsBefore, "前置：新 threadId 不应有任何历史 checkpoint");

        List<AgentStreamEvent> first = firstRun(threadId);

        // --- 挂起侧：事件与审批单 ---
        AgentStreamEvent approval = requireEvent(first, AgentStreamEventType.APPROVAL_REQUIRED);
        assertEquals(1, approval.frames().size(), "§7-2：挂起帧必须携带待审批清单供前端渲染");
        assertEquals(approval.frames().size(), approval.requestIds().size(),
                "§7-2：requestIds 必须与 frames 同序等长，前端按下标绑定审批卡片");
        // requestIds 必须是落库后的真实主键：与库内该轮审批单的 id 逐位相等，
        // 回填缺失（"null"）或顺序错位都会在这里红——错位会把「批准」打到另一个工具上。
        List<Long> emittedRequestIds = realPrimaryKeys(approval.requestIds());
        assertEquals(List.of(onlyRow(threadId).getId()), emittedRequestIds,
                "§7-2：requestIds 必须是审批单落库后的真实自增主键，且与 frames 同序");
        assertEquals(threadId, approval.threadId(), "§7-2：挂起帧的 threadId 必须是本轮 graph 业务键");
        assertLast(first, AgentStreamEventType.SUSPENDED);
        assertFalse(containsType(first, AgentStreamEventType.DONE),
                "§7-2：挂起轮绝不发 DONE，否则 web 层会落库半截答案");
        assertEquals(0, toolHits.get(), "§7-2：挂起期间工具绝不能执行");

        // --- 挂起侧：checkpoint 真的落到当前租户 schema ---
        assertEquals(1L, threadRowCount(threadId, false),
                "🔴 挂起后租户 schema 内必须有一条未释放的 graphthread(thread_name=threadId)："
                        + "落不到租户 schema 等于跨租户串写或根本没落库");
        assertTrue(checkpointCount(threadId) > 0,
                "🔴 挂起后 graphcheckpoint 必须有该 thread 的行，续跑全靠它");
        assertTrue(serializedStateCount(threadId) > 0,
                "🔴 state_data 必须按序列化器的 binaryPayload 结构落库，否则反序列化必然失败");
        assertEquals(0L, publicSchemaCheckpointTables(),
                "🔴 checkpoint 表只允许存在于租户 schema：public 下出现说明 search_path 没被租户路由");

        // --- 审批单侧：走真 Mapper 落库 ---
        ToolApprovalRequest pending = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.PENDING, pending.getStatus());
        assertEquals(REQUESTER_USER, pending.getRequesterUserId(),
                "§7-2：审批单必须归属原发起人，不能记成执行线程上残留的身份");
        assertEquals(QUERY, pending.getQueryText(), "§7-2：query_text 必须落原始问题，续跑落库靠它");
        assertEquals(threadId, pending.getThreadId());
        assertEquals(SESSION_ID, pending.getSessionId());

        // --- 批准：整批决策走真条件更新 ---
        decideAll(threadId, true, null);
        runWithTenantA(() -> assertTrue(approvalService.isResumeReady(threadId),
                "§7-2：整批决策后必须达到续跑条件"));

        // --- 续跑：挂起点必须从真 PG checkpoint 读回 ---
        List<AgentStreamEvent> resumed = resumeEvents(threadId);

        assertEquals(1, toolHits.get(), "§7-2：批准后工具必须在续跑中真实执行一次");
        assertTrue(toolInputs.get(0).contains("prod"),
                "§7-2：续跑执行的必须是挂起那次调用的入参，实际=" + toolInputs);
        assertLast(resumed, AgentStreamEventType.DONE);
        assertTrue(containsType(resumed, AgentStreamEventType.ANSWER_DELTA),
                "§7-2：续跑必须继续产出答案帧（答案连续）");
        assertTrue(checkpointCount(threadId) > 0,
                "🔴 续跑能跑到 DONE 即证明挂起点来自库里那份 checkpoint，此处再核对一次行仍可读");

        ToolApprovalRequest executed = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.EXECUTED, executed.getStatus(), "§7-2：续跑成功必须回填 EXECUTED");
        assertEquals("DONE", executed.getResumeState());
    }

    // ---------------- §7-6 / §7-26 真 saver：thread 不串轮 + threadId 五处一致 ----------------

    @Test
    void twoRoundsOnSameSessionGetIndependentCheckpointsAndConsistentThreadId() throws Exception {
        // 第一轮挂起
        String threadOne = newThreadId();
        List<AgentStreamEvent> first = firstRun(threadOne);
        assertLast(first, AgentStreamEventType.SUSPENDED);
        long firstRoundCheckpoints = checkpointCount(threadOne);
        assertTrue(firstRoundCheckpoints > 0, "§7-6：前置——第一轮已落 checkpoint");

        // 第二轮：同一 sessionId，模型再抛一次挂起（入参不同，用于区分执行归属）
        model.enqueue(toolCallResponse(newCallId(), TOOL_NAME, "{\"text\":\"staging\"}"));
        String threadTwo = newThreadId();
        List<AgentStreamEvent> second = firstRun(threadTwo);
        assertLast(second, AgentStreamEventType.SUSPENDED);

        // --- §7-26：五处 threadId 完全相同（graphthread.thread_name 是 RunnableConfig.threadId 的库内投影）---
        String firstFrameThread = requireEvent(first, AgentStreamEventType.APPROVAL_REQUIRED).threadId();
        String firstSuspendThread = requireEvent(first, AgentStreamEventType.SUSPENDED).threadId();
        assertEquals(threadOne, firstFrameThread, "§7-26：APPROVAL_REQUIRED 的 threadId 必须是本轮业务键");
        assertEquals(threadOne, firstSuspendThread, "§7-26：SUSPENDED 的 threadId 必须是本轮业务键");
        assertEquals(threadOne, onlyRow(threadOne).getThreadId(),
                "§7-26：审批单 thread_id 必须与 RunnableConfig.threadId 同源");
        assertEquals(1L, threadRowCount(threadOne, false),
                "§7-26：graphthread.thread_name 必须能按该业务键命中且仅命中一行");
        assertTrue(threadOne.matches("^ag:\\d{1,19}:[0-9a-fA-F-]{36}$"),
                "§7-26：threadId 必须匹配 ^ag:\\d{1,19}:{UUID}$，实际=" + threadOne);

        // --- §7-6：两轮 threadId 不同，审批单互不串 ---
        String secondFrameThread = requireEvent(second, AgentStreamEventType.APPROVAL_REQUIRED).threadId();
        assertNotEquals(firstFrameThread, secondFrameThread,
                "§7-6：同 sessionId 的两轮必须落在不同 threadId，否则 checkpoint 串轮");
        assertEquals(2, withTenantA(() -> mapperSession().getMapper(ToolApprovalRequestMapper.class)
                        .selectList(new LambdaQueryWrapper<ToolApprovalRequest>()
                                .eq(ToolApprovalRequest::getSessionId, SESSION_ID)))
                .stream()
                .map(ToolApprovalRequest::getThreadId)
                .filter(id -> id.equals(threadOne) || id.equals(threadTwo))
                .distinct().count(),
                "§7-6：同一 sessionId 的两轮审批单必须落在两个不同 thread_id 上");

        // --- §7-6：checkpoint 互不覆盖（真 PG 侧核对）---
        long secondRoundCheckpoints = checkpointCount(threadTwo);
        assertTrue(secondRoundCheckpoints > 0, "§7-6：第二轮也必须落自己的 checkpoint");
        assertEquals(firstRoundCheckpoints, checkpointCount(threadOne),
                "🔴 第二轮挂起不得改写第一轮的 checkpoint 行数（thread 串轮即此处归零或变化）");
        assertNotEquals(latestCheckpointId(threadOne), latestCheckpointId(threadTwo),
                "🔴 两轮的最新 checkpoint 必须是不同行，共用即互相覆盖");

        // --- 只批准第一轮：只能重放第一轮自己的挂起点 ---
        decideAll(threadOne, true, null);
        assertLast(resumeEvents(threadOne), AgentStreamEventType.DONE);
        assertEquals(1, toolInputs.size(), "§7-6：批准一轮只应执行一次工具");
        assertTrue(toolInputs.get(0).contains("prod"),
                "§7-6：续跑第一轮只能执行第一轮的入参，实际=" + toolInputs);
        assertEquals(ToolApprovalStatus.EXECUTED, onlyRow(threadOne).getStatus());
        assertEquals(ToolApprovalStatus.PENDING, onlyRow(threadTwo).getStatus(),
                "§7-6：第一轮续跑不得动第二轮的审批单");
        assertEquals("NONE", onlyRow(threadTwo).getResumeState(),
                "§7-6：第一轮续跑不得抢占第二轮的 resume_state");

        // --- 第二轮仍可独立续跑：其 checkpoint 未被第一轮覆盖 ---
        decideAll(threadTwo, true, null);
        assertLast(resumeEvents(threadTwo), AgentStreamEventType.DONE);
        assertEquals(2, toolInputs.size(), "§7-6：两轮各批准一次，工具应共执行两次");
        assertTrue(toolInputs.get(1).contains("staging"),
                "§7-6：第二轮必须执行自己那次挂起的调用，实际=" + toolInputs);
        assertEquals(ToolApprovalStatus.EXECUTED, onlyRow(threadTwo).getStatus());
    }

    // ---------------- §7-28 真 saver：续跑不得让 messages 翻倍 ----------------

    @Test
    void resumeMustNotDuplicateSuspendedMessages() throws Exception {
        String threadId = newThreadId();
        assertLast(firstRun(threadId), AgentStreamEventType.SUSPENDED);

        // 挂起时落库的那份 state：续跑必须以它为准，不得再追加请求侧消息
        List<String> suspendedMessages = messageSnapshot(withTenantA(() -> checkpointState(threadId)));
        assertTrue(suspendedMessages.size() >= 2,
                "§7-28：前置——挂起 state 内至少要有 user + 带 tool_call 的 assistant，实际="
                        + suspendedMessages.size());

        decideAll(threadId, true, null);
        assertLast(resumeEvents(threadId), AgentStreamEventType.DONE);

        List<String> resumedMessages = messageSnapshot(withTenantA(() -> checkpointState(threadId)));

        // 「包含」抓不到 AppendStrategy 的二次 append，必须逐条数出现次数
        for (String message : suspendedMessages) {
            long occurrences = resumedMessages.stream().filter(message::equals).count();
            assertEquals(1L, occurrences,
                    "🔴 §7-28：挂起前的消息在续跑 state 内出现了 " + occurrences + " 次（翻倍即 resume 把 "
                            + "checkpoint 既当基座又被框架 input 合并了一遍）。续跑后消息序列=" + resumedMessages);
        }
        // 前缀必须原样保留：整体替换会让续跑丢掉挂起时的 tool_call 上下文
        assertEquals(suspendedMessages, resumedMessages.subList(0, suspendedMessages.size()),
                "🔴 §7-28：续跑 state 的前缀必须与挂起 state 逐条一致，实际=" + resumedMessages);
        assertTrue(resumedMessages.size() > suspendedMessages.size(),
                "§7-28：续跑本轮的工具结果与最终答案必须追加在挂起消息之后，而不是替换掉它们");
    }

    // ---------------- §7-29 真 saver：续跑不注入请求侧 messages ----------------

    @Test
    void resumeMustNotReinjectRequestInputs() throws Exception {
        String threadId = newThreadId();
        assertLast(firstRun(threadId), AgentStreamEventType.SUSPENDED);
        decideAll(threadId, true, null);
        assertLast(resumeEvents(threadId), AgentStreamEventType.DONE);

        Map<String, Object> resumedState = withTenantA(() -> checkpointState(threadId));

        // resume 分支不注入 inputs，DEFAULT_INPUT_KEY 只能来自挂起时那份 checkpoint
        Object resumedInput = resumedState.get(OverAllState.DEFAULT_INPUT_KEY);
        assertNotNull(resumedInput,
                "🔴 §7-29：DEFAULT_INPUT_KEY 被置空说明 resume 误走了首次分支并重写 inputs");
        assertEquals(QUERY, String.valueOf(resumedInput),
                "§7-29：续跑沿用的原始输入必须仍是挂起那轮的用户问题");

        // 请求侧只发过一条 user 消息：续跑后仍只能有一条，多出的即 resume 重新注入
        long userMessages = messageSnapshot(resumedState).stream()
                .filter(m -> m.startsWith("UserMessage"))
                .count();
        assertEquals(1L, userMessages,
                "🔴 §7-29：resume 分支若注入 messages，请求侧 user 消息会被再追加一遍，实际="
                        + messageSnapshot(resumedState));
    }

    // ---------------- §7-30 真 saver：执行 ID 复用而非重新生成 ----------------

    @Test
    void resumeReusesFirstGraphExecutionId() throws Exception {
        String threadId = newThreadId();
        assertLast(firstRun(threadId), AgentStreamEventType.SUSPENDED);
        String executionIdBefore = executionId(withTenantA(() -> checkpointState(threadId)));
        assertNotNull(executionIdBefore, "§7-30：前置——首次链路 stateCreate 必须已注入执行 ID");

        decideAll(threadId, true, null);
        assertLast(resumeEvents(threadId), AgentStreamEventType.DONE);

        String executionIdAfter = executionId(withTenantA(() -> checkpointState(threadId)));
        assertNotNull(executionIdAfter, "§7-30：续跑后执行 ID 为空，观测/指标会被静默跳过");
        assertEquals(executionIdBefore, executionIdAfter,
                "🔴 §7-30：续跑必须复用首次的 execution id，出现新值说明 state 被重新创建");
    }

    // ---------------- §7-11 后半条（缺口 G-2）：绕过 /decide 400 强行续跑 ----------------

    /**
     * §7-11 后半条：<b>绕过</b> {@code /decide} 的整批 400、只决策整批中的一张时强行续跑，
     * 框架 {@code validateFeedback} 必须返回 false <b>重新挂起</b>，且<b>不重复落 PENDING 单</b>。
     *
     * <p>整批约束有两条防线：{@code ToolApprovalController} 的 400 是第一道（已由
     * {@code ToolApprovalControllerTest} 两支覆盖）；第二道在框架内部——有人直连 Service/DB
     * 造出「部分决策」时，graph 不能带着半批反馈往下跑。第二道此前无载体，本用例补齐。
     *
     * <p>为什么绕开 {@code resumeService.resume}：它自身的 {@code requireResumeReady} 会先以
     * 「存在未决策单」拒掉请求（那是 Service 层的第三道防线），根本触达不到框架的
     * {@code validateFeedback}。故此处按 {@code buildConfig} 的同构方式手工拼一份<b>只含一张反馈</b>
     * 的 config，直接驱动 executor，复刻「反馈残缺」这一唯一能触达第二道防线的形态。
     */
    @Test
    void forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows() throws Exception {
        String threadId = newThreadId();
        // 一轮内两个 tool_call → 整批两张 PENDING 单，这正是 /decide 整批校验要保护的对象。
        // 清掉 @BeforeEach 预置的单工具脚本，改塞一条含两个 tool_call 的响应（同类内可访问嵌套类私有字段）。
        model.script.clear();
        model.enqueue(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall(newCallId(), "function", TOOL_NAME, "{\"text\":\"prod\"}"),
                        new AssistantMessage.ToolCall(newCallId(), "function", TOOL_NAME,
                                "{\"text\":\"staging\"}")))
                .build()))));
        assertLast(firstRun(threadId), AgentStreamEventType.SUSPENDED);

        List<ToolApprovalRequest> batch = rowsOf(threadId);
        assertEquals(2, batch.size(), "§7-11：一轮内两个 tool_call 必须恰好落两张 PENDING 单");
        assertEquals(0L, toolHits.get(), "§7-11：挂起期间工具绝不能执行");
        int roundEpoch = ToolApprovalService.latestResumeEpoch(batch);

        // 绕过 /decide 的整批校验：直接走 Service 只决策其中一张，人为造出「部分决策」
        ToolApprovalRequest decidedOnly = batch.get(0);
        int updated = withTenantA(() -> approvalService.decideGraphBatch(TENANT_A, threadId,
                List.of(new ToolApprovalService.GraphDecision(decidedOnly.getId(), true, null))));
        assertEquals(1, updated, "§7-11：前置——单张决策必须命中一行");

        // 只带这一张反馈续跑：另一张 tool_call 无反馈，validateFeedback 应判 false
        InterruptionMetadata halfFeedback = InterruptionMetadata.builder()
                .addToolFeedback(InterruptionMetadata.ToolFeedback.builder()
                        .id(decidedOnly.getToolCallId())
                        .name(decidedOnly.getToolName())
                        .arguments(decidedOnly.getArgsJson())
                        .result(FeedbackResult.APPROVED)
                        .build())
                .build();
        TenantContextSnapshot snapshot = TenantContextSnapshot.of(TENANT_A, SCHEMA_A);
        RunnableConfig config = RunnableConfig.builder()
                .threadId(threadId)
                .addHumanFeedback(halfFeedback)
                .addMetadata(AgentApprovalResumeService.RESUME_FEEDBACK_METADATA_KEY, halfFeedback)
                .addMetadata(TenantContextSnapshot.METADATA_KEY, snapshot)
                .build();

        setRequestContext();
        List<AgentStreamEvent> forced = executor.executeStream(List.of(), SESSION_ID, threadId, config,
                        new ResumeInputs(Map.of()), new AtomicBoolean(false),
                        TenantStreamContext.forResume(snapshot), pool, 60, 5)
                .collectList().block(Duration.ofSeconds(60));
        assertNotNull(forced, "§7-11：强行续跑流必须正常终止");

        // ① 重新挂起：绝不带着半批反馈跑到 DONE（跑过去就等于未审批工具被放行）
        assertLast(forced, AgentStreamEventType.SUSPENDED);
        assertFalse(containsType(forced, AgentStreamEventType.DONE),
                "🔴 §7-11：反馈残缺时不得产出 DONE，否则第二道防线失效、未审批工具已执行");
        assertEquals(0L, toolHits.get(), "🔴 §7-11：反馈残缺期间工具绝不能执行");

        // ② 不重复落单：行数、轮次、主键集合三者全部不变
        //    （重新挂起会以 MAX(epoch)+1 再落一次，靠 (tenant_id, tool_call_id) 唯一索引
        //     ON CONFLICT DO NOTHING 兜住；若唯一索引或回查写错，这里会多出孤儿单或换轮次）
        //    判别力登记（E-1）：epoch 断言独立可杀——若在 ToolApprovalService.insertGraphRequest
        //    的幂等命中分支把既有单 resume_epoch 刷成新一轮（模拟「重新挂起换轮次」缺陷），
        //    本用例仅在 :465 转红而行数/主键/状态三条不受影响，已实测红→恢复→绿。
        List<ToolApprovalRequest> after = rowsOf(threadId);
        assertEquals(batch.size(), after.size(),
                "🔴 §7-11：强行续跑后不得新增审批单，实际=" + after.size() + " 条");
        assertEquals(roundEpoch, ToolApprovalService.latestResumeEpoch(after),
                "🔴 §7-11：重新挂起不得开出新一轮 epoch，否则前端整批判定会错位");
        assertEquals(ids(batch), ids(after),
                "§7-11：重新挂起命中的必须是同一批已有单，不得换主键");

        // ③ 已决策那张保持 APPROVED（不被重新挂起改写回 PENDING），未决策那张仍 PENDING：
        //    前端整批判定据此继续要求补齐第二张，而不是把残缺轮次误报成可续跑
        assertEquals(ToolApprovalStatus.APPROVED, statusOf(after, decidedOnly.getId()),
                "🔴 §7-11：已批准的单不得被重新挂起改写回 PENDING，否则审批结果丢失");
        assertEquals(ToolApprovalStatus.PENDING, statusOf(after, batch.get(1).getId()),
                "§7-11：未决策的单必须保持 PENDING，整批判定才能继续拦住这一轮");
    }

    /**
     * 该 threadId 下的全部 GRAPH 审批单（按 id 升序）。
     *
     * <p>必须关闭会话：{@link #mapperSession()} 每次开新会话，不关会累积占用连接，
     * 把 {@code appDs} 的 16 条连接耗尽后其它用例会在取连接处超时 30s。
     */
    private List<ToolApprovalRequest> rowsOf(String threadId) {
        return withTenantA(() -> {
            try (SqlSession session = mapperSession()) {
                return session.getMapper(ToolApprovalRequestMapper.class)
                        .selectByThreadId(TENANT_A, threadId);
            }
        });
    }

    private static List<Long> ids(List<ToolApprovalRequest> rows) {
        return rows.stream().map(ToolApprovalRequest::getId).toList();
    }

    private static String statusOf(List<ToolApprovalRequest> rows, Long id) {
        return rows.stream()
                .filter(row -> row.getId().equals(id))
                .map(ToolApprovalRequest::getStatus)
                .findFirst()
                .orElseThrow(() -> new AssertionError("审批单消失，id=" + id));
    }

    // ---------------- 链路驱动 ----------------

    /** 首轮：请求线程持有租户 A 身份，走完整流式链路直到挂起收尾。 */
    private List<AgentStreamEvent> firstRun(String threadId) {
        setRequestContext();
        TenantStreamContext ctx = TenantStreamContext.captureNow();
        List<AgentStreamEvent> events = executor.executeStream(
                List.of(new UserMessage(QUERY)), SESSION_ID, threadId, null, null,
                new AtomicBoolean(false), ctx, pool, 60, 5)
                .collectList().block(Duration.ofSeconds(60));
        assertNotNull(events, "首轮流必须正常终止");
        return events;
    }

    /**
     * 续跑：请求线程身份是<b>审批操作人</b>（与原发起人不同），
     * 但落库归属与 checkpoint 定位必须由审批单里的原发起人/租户决定。
     */
    private List<AgentStreamEvent> resumeEvents(String threadId) {
        setRequestContext();
        ResumeStream stream = resumeService.resume(new ResumeCommand(threadId, TENANT_A, REQUESTER_USER,
                new AtomicBoolean(false)));
        List<AgentStreamEvent> events = stream.events().collectList().block(Duration.ofSeconds(60));
        assertNotNull(events, "续跑流必须正常终止");
        assertEquals(QUERY, stream.queryText(), "§7-2：续跑落库用的 query 必须来自审批单");
        assertEquals(REQUESTER_USER, stream.requesterUserId(),
                "🔴 续跑归属必须是原发起人，不是审批操作人");
        return events;
    }

    /** 整批决策：走真 {@code decideGraphBatch}，含其 PENDING + GRAPH 条件更新。 */
    private void decideAll(String threadId, boolean approved, String reason) {
        List<ToolApprovalRequest> rows = withTenantA(() -> mapperSession()
                .getMapper(ToolApprovalRequestMapper.class)
                .selectByThreadId(TENANT_A, threadId));
        List<ToolApprovalService.GraphDecision> decisions = rows.stream()
                .map(row -> new ToolApprovalService.GraphDecision(row.getId(), approved, reason))
                .toList();
        int updated = withTenantA(() -> approvalService.decideGraphBatch(
                TENANT_A, threadId, decisions));
        assertEquals(rows.size(), updated, "§7-2：整批决策应全部命中，未命中说明条件更新写错");
    }

    private String newThreadId() {
        return "ag:" + TENANT_A + ":" + UUID.randomUUID();
    }

    /**
     * 把挂起帧的 requestIds 解析成真实主键：必须是 {@code "null"} 之外的正整数字符串。
     *
     * <p>{@code StreamingAgentExecutor} 用 {@code String.valueOf(req.getId())} 组装该字段，
     * 回填缺失时得到的是字面量 {@code "null"}，这里必须让它红而不是静默通过。
     */
    private static List<Long> realPrimaryKeys(List<String> requestIds) {
        assertNotNull(requestIds, "挂起帧必须携带 requestIds");
        return requestIds.stream().map(raw -> {
            long id;
            try {
                id = Long.parseLong(raw);
            } catch (NumberFormatException e) {
                throw new AssertionError("§7-2：requestId 必须是落库后的真实自增主键，实际=" + raw, e);
            }
            assertTrue(id > 0L, "§7-2：requestId 必须是正整数主键，实际=" + raw);
            return id;
        }).toList();
    }

    private ToolApprovalRequest onlyRow(String threadId) {
        List<ToolApprovalRequest> rows = withTenantA(() -> mapperSession()
                .getMapper(ToolApprovalRequestMapper.class)
                .selectByThreadId(TENANT_A, threadId));
        assertEquals(1, rows.size(), "一轮挂起应恰好落一张审批单，实际=" + rows.size());
        return rows.get(0);
    }

    private static SqlSession mapperSession() {
        return sessionFactory.openSession(true);
    }

    private static void assertLast(List<AgentStreamEvent> events, AgentStreamEventType type) {
        assertEquals(type, events.get(events.size() - 1).type(),
                "末帧类型不符，实际=" + events.stream().map(e -> e.type().name())
                        .collect(Collectors.joining(",")));
    }

    private static AgentStreamEvent requireEvent(List<AgentStreamEvent> events, AgentStreamEventType type) {
        return events.stream().filter(e -> e.type() == type).findFirst()
                .orElseThrow(() -> new AssertionError("缺少事件：" + type));
    }

    private static boolean containsType(List<AgentStreamEvent> events, AgentStreamEventType type) {
        return events.stream().anyMatch(e -> e.type() == type);
    }

    /** 请求线程上下文：与生产一致由过滤器铺好，schema 名与 {@code tenantMapper} 反查值同源。 */
    private static void setRequestContext() {
        TenantContext.setTenantId(TENANT_A);
        TenantContext.setTenantCode("acme");
        TenantContext.setUserId(REQUESTER_USER);
        TenantContext.setSchema(SCHEMA_A);
        TenantContext.setSessionId(SESSION_ID);
    }

    private static <T> T withTenantA(java.util.concurrent.Callable<T> body) {
        setRequestContext();
        try {
            return body.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            TenantContext.clear();
        }
    }

    private static void runWithTenantA(Runnable body) {
        withTenantA(() -> {
            body.run();
            return null;
        });
    }

    /** 无 Spring 容器时 Lambda 条件解析列名需预先注册实体元数据，否则 MP 报「找不到 lambda cache」。 */
    private static void initEntityTableInfo() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                ToolApprovalRequest.class);
    }

    // ---------------- 真 PG checkpoint 表断言 ----------------

    /**
     * 按业务键统计 checkpoint 行数。
     *
     * <p>关联只走 {@code thread_name}：{@code graphthread.thread_id} 是框架自己生成的 UUID，
     * 与业务键 {@code ag:{tenantId}:{UUID}} 无对应关系。表名一律小写：DDL 里未加引号的
     * {@code GraphThread} 会被 PostgreSQL 折叠成小写。
     */
    private static long checkpointCount(String threadId) {
        return scalar("""
                SELECT COUNT(*) FROM %1$s.graphcheckpoint c
                  JOIN %1$s.graphthread t ON t.thread_id = c.thread_id
                 WHERE t.thread_name = ?
                """.formatted(SCHEMA_A), threadId);
    }

    private static long threadRowCount(String threadId, boolean released) {
        return scalar("""
                SELECT COUNT(*) FROM %1$s.graphthread
                 WHERE thread_name = ? AND is_released = ?
                """.formatted(SCHEMA_A), threadId, released);
    }

    /** state_data 必须是序列化器写出的 {@code {"binaryPayload": ...}} 结构。 */
    private static long serializedStateCount(String threadId) {
        return scalar("""
                SELECT COUNT(*) FROM %1$s.graphcheckpoint c
                  JOIN %1$s.graphthread t ON t.thread_id = c.thread_id
                 WHERE t.thread_name = ? AND c.state_data ->> 'binaryPayload' IS NOT NULL
                """.formatted(SCHEMA_A), threadId);
    }

    /** public 下不允许出现 checkpoint 表：出现即说明写入没走租户 search_path。 */
    private static long publicSchemaCheckpointTables() {
        return scalar("""
                SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = 'public'
                   AND lower(table_name) IN ('graphcheckpoint', 'graphthread')
                """);
    }

    private static long scalar(String sql, Object... args) {
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 该业务键下最新一条 checkpoint 的主键，用于核对两轮没有共用同一行。 */
    private static String latestCheckpointId(String threadId) {
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT c.checkpoint_id::text FROM %1$s.graphcheckpoint c
                       JOIN %1$s.graphthread t ON t.thread_id = c.thread_id
                      WHERE t.thread_name = ?
                      ORDER BY c.saved_at DESC, c.checkpoint_id::text
                      LIMIT 1
                     """.formatted(SCHEMA_A))) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "查不到 checkpoint：" + threadId);
                return rs.getString(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 读取该业务键最新一条 checkpoint 的反序列化 state。
     *
     * <p>必须走真 saver 而不是直接查 {@code state_data} 列：库里是序列化器写出的 Base64 二进制，
     * 只有 saver 的读取路径能还原成消息对象。config 的 metadata 必须携带租户快照，否则
     * {@code AgentTenantPostgresSaver} 的读钩子直接 fail-fast —— 这本身也是被测行为。
     */
    private static Map<String, Object> checkpointState(String threadId) {
        RunnableConfig config = RunnableConfig.builder()
                .threadId(threadId)
                .addMetadata(TenantContextSnapshot.METADATA_KEY, TenantContextSnapshot.captureNow())
                .build();
        Checkpoint checkpoint = saver.get(config)
                .orElseThrow(() -> new AssertionError("threadId 无 checkpoint：" + threadId));
        return checkpoint.getState();
    }

    /** state 内的 messages 归一化成字符串序列，便于逐条比对是否被二次 append。 */
    private static List<String> messageSnapshot(Map<String, Object> state) {
        Object raw = state.get("messages");
        assertTrue(raw instanceof List<?>, "state 内 messages 必须是列表，实际=" + raw);
        return ((List<?>) raw).stream().map(String::valueOf).toList();
    }

    private static String executionId(Map<String, Object> state) {
        Object value = state.get(GraphLifecycleListener.EXECUTION_ID_KEY);
        return value == null ? null : String.valueOf(value);
    }

    // ---------------- 装配 ----------------
    @BeforeAll
    static void setUpContainer() throws Exception {
        pg = new PostgreSQLContainer<>("postgres:16-alpine");
        pg.start();
        superDs = dataSource(pg.getUsername(), pg.getPassword(), 4);

        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA_A);
            st.execute(CURRENT_TENANT_ID_FN);
            st.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + APP_ROLE + "') THEN "
                    + "CREATE ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; ELSE "
                    + "ALTER ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; END IF; END $$;");
            st.execute("GRANT CONNECT ON DATABASE " + pg.getDatabaseName() + " TO " + APP_ROLE);
            st.execute("GRANT USAGE ON SCHEMA public TO " + APP_ROLE);
            st.execute("GRANT USAGE ON SCHEMA " + SCHEMA_A + " TO " + APP_ROLE);
            for (String ddl : productionApprovalDdl()) {
                st.execute(ddl);
            }
            for (String ddl : productionCheckpointDdl()) {
                st.execute(ddl);
            }
            // 生产由 createTenantSchema 统一授权，DDL 文本里只有序列权限，表权限须补上
            st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + SCHEMA_A
                    + ".tool_approval_request TO " + APP_ROLE);
        }

        appDs = dataSource(APP_ROLE, APP_PASSWORD, 16);
        sessionFactory = buildSessionFactory(appDs);

        // saver 必须在持有 TenantContext 的线程上构造：PostgresSaver 构造期即取连接
        saver = withTenantA(() -> {
            PostgresSaver.Builder builder = PostgresSaver.builder()
                    .stateSerializer(new AgentGraphStateSerializer())
                    // 表已由 superuser 预建，应用身份无 CREATE 权限（42501 由方法内吞掉）
                    .createTables(false);
            AgentTenantPostgresSaver created = AgentTenantPostgresSaver.create(
                    builder, new TenantAwareDataSource(appDs));
            created.ensureTablesForCurrentTenant(false);
            return created;
        });
    }

    @AfterAll
    static void tearDownContainer() {
        if (appDs != null) {
            appDs.close();
        }
        if (superDs != null) {
            superDs.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    @BeforeEach
    void setUpChain() {
        TenantContext.clear();
        initEntityTableInfo();
        approvalService = new ToolApprovalService(mapperProxy(), new ApprovalProperties(),
                new ToolApprovalMetrics(new SimpleMeterRegistry()));

        toolHits = new AtomicInteger();
        toolInputs = new CopyOnWriteArrayList<>();
        model = new ScriptedChatModel();
        model.enqueue(toolCallResponse(newCallId(), TOOL_NAME, "{\"text\":\"prod\"}"));
        ReactAgent agent = ReactAgent.builder()
                .name("real-saver-agent")
                .model(model)
                .tools(List.of(deployTool()))
                .hooks(List.of(HumanInTheLoopHook.builder().approvalOn(TOOL_NAME, "高危发布").build()))
                .saver(saver)
                .enableLogging(false)
                .build();
        TenantReactAgentProvider provider = mock(TenantReactAgentProvider.class);
        when(provider.agentFor(any())).thenReturn(agent);

        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        when(recorder.captureToolContext()).thenReturn("ctx");
        pool = Executors.newFixedThreadPool(2);
        executor = new StreamingAgentExecutor(provider, recorder, new NodeOutputMapper(),
                new SimpleMeterRegistry(), approvalService);
        resumeService = resumeService(recorder);
    }

    @AfterEach
    void tearDownChain() {
        pool.shutdownNow();
        TenantContext.clear();
    }

    /**
     * Mapper 代理：每次调用都从 SqlSessionFactory 开新会话，让 {@code TenantSchemaInterceptor}
     * 有机会按<b>当前线程</b>的 TenantContext 重设 search_path —— saver 与 Mapper 都在框架调度
     * 线程上跑，复用长会话会把 search_path 冻在第一个租户上。
     */
    private static ToolApprovalRequestMapper mapperProxy() {
        ToolApprovalRequestMapper proxy = (ToolApprovalRequestMapper) java.lang.reflect.Proxy.newProxyInstance(
                ToolApprovalRequestMapper.class.getClassLoader(),
                new Class<?>[]{ToolApprovalRequestMapper.class},
                (instance, method, args) -> {
                    try (SqlSession session = mapperSession()) {
                        return method.invoke(session.getMapper(ToolApprovalRequestMapper.class),
                                args == null ? new Object[0] : args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause() instanceof RuntimeException re ? re
                                : new IllegalStateException(e.getCause());
                    }
                });
        return proxy;
    }

    private AgentApprovalResumeService resumeService(ToolCallRecorder recorder) {
        RagAgentService ragAgentService = mock(RagAgentService.class);
        when(ragAgentService.getStreamExecutorPool()).thenReturn(pool);
        when(ragAgentService.getStreamIdleTimeoutSeconds()).thenReturn(60L);
        when(ragAgentService.getAgentTimeoutMinutes()).thenReturn(5);

        TenantMapper tenantMapper = mock(TenantMapper.class);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT_A);
        tenant.setTenantCode("acme");
        tenant.setSchemaName(SCHEMA_A);
        when(tenantMapper.selectById(TENANT_A)).thenReturn(tenant);

        return new AgentApprovalResumeService(CircuitBreakerRegistry.ofDefaults(), executor,
                mapperProxy(), approvalService, ragAgentService, tenantMapper, recorder,
                new ToolApprovalMetrics(new SimpleMeterRegistry()));
    }

    private ToolCallback deployTool() {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder()
                        .name(TOOL_NAME)
                        .description("发布服务")
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                toolHits.incrementAndGet();
                toolInputs.add(toolInput);
                return "deployed:" + toolInput;
            }
        };
    }

    // ---------------- 装配辅助 ----------------

    private static HikariDataSource dataSource(String user, String password, int maxPool) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(pg.getJdbcUrl());
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(maxPool);
        return new HikariDataSource(cfg);
    }

    /** 装配范式对齐 workflow 侧 IT：真 {@link TenantSchemaInterceptor}，不加载 Spring 上下文。 */
    private static SqlSessionFactory buildSessionFactory(javax.sql.DataSource dataSource) throws Exception {
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantSchemaInterceptor());
        factory.setPlugins(interceptor);
        SqlSessionFactory created = factory.getObject();
        assertNotNull(created);
        created.getConfiguration().setMapUnderscoreToCamelCase(true);
        created.getConfiguration().addMapper(ToolApprovalRequestMapper.class);
        return created;
    }

    /** 从生产 DDL 文本切出审批单相关语句（反射拿包私有方法，方法体不触碰依赖字段）。 */
    private static List<String> productionApprovalDdl() throws Exception {
        Constructor<?> ctor = TenantServiceImpl.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        Object service = ctor.newInstance(new Object[ctor.getParameterCount()]);
        StringBuilder all = new StringBuilder();
        for (String methodName : List.of("buildCreateTableSql", "buildCreateIndexSql")) {
            Method method = TenantServiceImpl.class.getDeclaredMethod(methodName, String.class);
            method.setAccessible(true);
            all.append((String) method.invoke(service, SCHEMA_A)).append('\n');
        }
        return split(all.toString(), "tool_approval_request");
    }

    /** checkpoint 表 DDL 取自生产唯一来源 {@link WorkflowDdl}，与 saver 内置结构同源。 */
    private static List<String> productionCheckpointDdl() {
        List<String> statements = split(WorkflowDdl.build(SCHEMA_A), "Graph");
        assertTrue(statements.stream().anyMatch(s -> s.contains("GraphCheckpoint")),
                "未能从 WorkflowDdl 切出 checkpoint 建表语句，本 IT 的前置已失效");
        return statements;
    }

    private static List<String> split(String ddl, String keyword) {
        List<String> statements = new ArrayList<>();
        for (String raw : ddl.split(";")) {
            String statement = raw.lines()
                    .filter(line -> !line.trim().startsWith("--"))
                    .collect(Collectors.joining("\n"))
                    .trim();
            if (!statement.isEmpty() && statement.contains(keyword)) {
                statements.add(statement);
            }
        }
        return statements;
    }

    // ---------------- 脚本化模型 ----------------

    /** 首轮返回 tool_call 触发挂起，其后一律返回固定答案。 */
    static final class ScriptedChatModel implements ChatModel {

        private final java.util.concurrent.ConcurrentLinkedDeque<ChatResponse> script =
                new java.util.concurrent.ConcurrentLinkedDeque<>();

        void enqueue(ChatResponse response) {
            script.addLast(response);
        }

        @Override
        public ChatResponse call(Prompt prompt) {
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
            return ChatOptions.builder().model("real-saver-model").build();
        }
    }

    private static ChatResponse toolCallResponse(String id, String name, String arguments) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments)))
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }
}
