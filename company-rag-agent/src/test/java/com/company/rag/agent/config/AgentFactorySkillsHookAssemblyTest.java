package com.company.rag.agent.config;

import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.skills.SkillsInterceptor;
import com.company.rag.agent.approve.AgentApprovalToolRegistry;
import com.company.rag.agent.tool.TenantToolCallbackProvider;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * §7-13 装配层：{@link AgentFactory} 真实构造出来的 {@code skillsHook} 必须<b>没有</b>
 * 配置 {@code groupedTools}。
 *
 * <p><b>为什么断言「没有」而不是「有」</b>：框架的 {@code SkillsInterceptor} 会在模型读完
 * 某个技能后，把 {@code groupedTools} 里绑定的工具<b>动态加进本轮请求</b>，并经
 * {@code AgentLlmNode} 写入 {@code RunnableConfig.context()} 的 {@code _DYNAMIC_TOOL_CALLBACKS_}。
 * 字节码实测（1.1.2.2）{@code AgentToolNode#resolveFromConfigMetadata} 在按构建期快照
 * {@code toolCallbacks} 找不到工具名时，会退回该上下文取回调 —— 也就是说动态注入的工具
 * <b>会真的被执行</b>。而它不在构建期工具快照里，因此：
 * <ul>
 *   <li>不经过审批兜底门（门在 {@code AggregatedToolCallbackProvider} 包装的 doCall 里，
 *       动态回调若是裸实现就完全绕开）；</li>
 *   <li>不经过审计包装（同上）；</li>
 *   <li>{@code HumanInTheLoopHook} 按工具名配置挂起，动态工具名一旦与审批集合不一致即形成旁路。</li>
 * </ul>
 * 本仓库的技能 frontmatter 只有 name/description/read_when/version，<b>没有任何工具声明</b>，
 * 「技能→工具」没有机器可读来源，故生产不配 groupedTools 是当前的正确形态。
 *
 * <p><b>本用例红了意味着什么</b>：有人给生产装配加上了 groupedTools。此时必须先回答
 * 「这些动态工具走不走审批门与审计」，并把它们纳入 {@code approvalToolNames()}，
 * 否则就是引入一条绕过审批的工具执行通道。<b>不要只把断言改成期望值了事。</b>
 */
class AgentFactorySkillsHookAssemblyTest {

    @Test
    void productionSkillsHookMustNotExposeGroupedTools() throws Exception {
        AgentApprovalToolRegistry approvalToolRegistry = mock(AgentApprovalToolRegistry.class);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(java.util.Set.of());

        AgentFactory factory = new AgentFactory(
                mock(ChatModel.class),
                mock(ToolCallbackProvider.class),
                mock(TenantToolCallbackProvider.class),
                approvalToolRegistry,
                mock(DataSource.class),
                locateSkillBase().toString(),
                15);

        SkillsAgentHook skillsHook = readSkillsHook(factory);
        // 前置：装配本身必须成立且技能确实扫到了，否则下面「没配 groupedTools」是空断言
        assertTrue(skillsHook.getSkillCount() > 0,
                "前置：技能注册表必须扫到技能，否则本用例退化为空断言");

        List<ModelInterceptor> interceptors = skillsHook.getModelInterceptors();
        SkillsInterceptor skillsInterceptor = interceptors.stream()
                .filter(SkillsInterceptor.class::isInstance)
                .map(SkillsInterceptor.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "前置：skillsHook 必须向框架贡献 SkillsInterceptor，实际拦截器=" + interceptors));

        Map<String, List<ToolCallback>> groupedTools = skillsInterceptor.getGroupedTools();
        assertTrue(groupedTools == null || groupedTools.isEmpty(),
                "🔴 §7-13：生产装配给 skillsHook 配了 groupedTools。框架会把这些工具动态注入本轮请求"
                        + "并绕过构建期审批门与审计包装，必须先确认其审批与审计归属并纳入 approvalToolNames()"
                        + "，不得只放宽本断言。实际=" + groupedTools);
        assertEquals(0, groupedTools == null ? 0 : groupedTools.size(),
                "§7-13：动态工具集必须为空，见类注释的安全不变式说明");
    }

    /**
     * 读取生产装配的 skillsHook。
     *
     * <p>用反射而非新增 getter：该字段是工厂的内部装配细节，为测试开放公开访问器
     * 等于把它变成对外契约。仓库内已有 10 个测试类使用反射触达内部状态，属既有做法。
     */
    private static SkillsAgentHook readSkillsHook(AgentFactory factory) throws Exception {
        Field field = AgentFactory.class.getDeclaredField("skillsHook");
        field.setAccessible(true);
        Object value = field.get(factory);
        assertNotNull(value, "AgentFactory 必须持有 skillsHook 实例");
        return (SkillsAgentHook) value;
    }

    /**
     * 定位技能根目录：测试工作目录是 {@code company-rag-agent}，仓库根在上一级；
     * 与 {@code SkillsHookRuntimeTest} 同样的向上查找，避免写死绝对路径。
     */
    private static java.nio.file.Path locateSkillBase() {
        java.nio.file.Path cursor = java.nio.file.Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 4 && cursor != null; depth++, cursor = cursor.getParent()) {
            java.nio.file.Path candidate = cursor.resolve("agent_skills");
            if (java.nio.file.Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 agent_skills 目录，无法验证生产装配");
    }
}
