package com.company.rag.agent.checkpoint;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * checkpoint 钩子的租户快照还原契约。
 *
 * <p>快照的两个生产端（{@code StreamingAgentExecutor.configWithTenantSnapshot} 与
 * {@code AgentApprovalResumeService.buildConfig}）放进 metadata 的都是
 * {@link TenantContextSnapshot} <b>对象</b>——工具侧同样按对象取用
 * （{@code AggregatedToolCallbackProvider.tenantSnapshotOf}）。因此 saver 侧必须按对象识别，
 * 否则每次 checkpoint 读写都会 fail-fast，挂起链路整体不可用。
 *
 * <p>被校验方法是 private 的钩子内部实现，测试用反射直接驱动，避免为了测试而放宽生产可见性。
 */
class AgentTenantPostgresSaverSnapshotTest {

    @AfterEach
    void clearContext() {
        TenantContext.clear();
    }

    /** 正常：metadata 携带快照对象时还原成功，并把租户上下文写回当前线程。 */
    @Test
    void applySnapshotFrom_snapshotObject_restoresThreadContext() throws Exception {
        TenantContext.setTenantId(7L);
        TenantContext.setSchema("tenant_demo");
        TenantContextSnapshot captured = TenantContextSnapshot.captureNow();
        TenantContext.clear();

        RunnableConfig config = RunnableConfig.builder()
                .threadId("ag:7:11111111-1111-1111-1111-111111111111")
                .addMetadata(TenantContextSnapshot.METADATA_KEY, captured)
                .build();

        TenantContextSnapshot restored = invokeApplySnapshotFrom(config);

        assertInstanceOf(TenantContextSnapshot.class, restored);
        assertEquals(7L, TenantContext.getTenantId());
        assertEquals("tenant_demo", TenantContext.getSchema());
    }

    /** 异常：metadata 缺键时必须 fail-fast，不得沿用调度线程上残留的其他租户上下文。 */
    @Test
    void applySnapshotFrom_missingSnapshot_throws() throws Exception {
        RunnableConfig config = RunnableConfig.builder().threadId("ag:7:x").build();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> invokeApplySnapshotFrom(config));
        assertTrue(error.getMessage().contains(TenantContextSnapshot.METADATA_KEY));
    }

    /** 异常：非法规约（如 JSON 反序列化后的 Map）不得被当作快照接受。 */
    @Test
    void applySnapshotFrom_mapValue_throws() {
        RunnableConfig config = RunnableConfig.builder()
                .threadId("ag:7:x")
                .addMetadata(TenantContextSnapshot.METADATA_KEY, Map.of("tenantId", 7L))
                .build();

        assertThrows(IllegalStateException.class, () -> invokeApplySnapshotFrom(config));
    }

    private static TenantContextSnapshot invokeApplySnapshotFrom(RunnableConfig config) throws Exception {
        Method method = AgentTenantPostgresSaver.class
                .getDeclaredMethod("applySnapshotFrom", RunnableConfig.class);
        method.setAccessible(true);
        // 该方法只读 config 与 ThreadLocal，不触碰数据源，故可用 mock 实例直接反射执行真实方法体
        AgentTenantPostgresSaver saver = org.mockito.Mockito.mock(AgentTenantPostgresSaver.class);
        try {
            return (TenantContextSnapshot) method.invoke(saver, config);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }
}
