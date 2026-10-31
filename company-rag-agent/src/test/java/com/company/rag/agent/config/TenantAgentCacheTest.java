package com.company.rag.agent.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.company.rag.agent.tool.TenantToolCallbackProvider;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link TenantAgentCache} 单测：缓存命中/失效/LRU 驱逐，以及跨租户一致性守卫。
 *
 * <p>桩策略：{@code factory.create} 每次返回一个<b>全新</b>的 ReactAgent mock，
 * 因此「同一租户两次取值 isSameAs」只能由缓存命中解释（若缓存失效，两次必然拿到不同对象），
 * 而「失效后重新取值 isNotSameAs」也确实反映了重建。若桩返回 null（未打桩的默认值），
 * {@code computeIfAbsent} 不会缓存 null，断言会全部退化成无意义比较。
 */
class TenantAgentCacheTest {

    private AgentFactory factory;
    private TenantToolCallbackProvider toolProvider;
    private TenantAgentCache cache;

    @BeforeEach
    void setUp() {
        factory = mock(AgentFactory.class);
        toolProvider = mock(TenantToolCallbackProvider.class);
        when(toolProvider.tenantCallbacks()).thenReturn(List.of());
        // 每次重建都给一个新 mock：实例身份只能来自缓存，不能来自桩的稳定引用
        when(factory.create(any(), any())).thenAnswer(invocation -> mock(ReactAgent.class));
        cache = new TenantAgentCache(factory, toolProvider, 2);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    /** 与守卫保持一致：取 tenantId 的实例前，线程上下文必须是同一租户 */
    private ReactAgent agentFor(Long tenantId) {
        TenantContext.setTenantId(tenantId);
        return cache.agentFor(tenantId);
    }

    @Test
    void sameTenantReturnsSameInstance() {
        ReactAgent first = agentFor(1L);
        ReactAgent second = agentFor(1L);

        assertThat(second).isSameAs(first);
        verify(factory, times(1)).create(eq(1L), any());
    }

    @Test
    void nullTenantBuildsDefaultWithoutTenantTools() {
        // 无租户入口（后台任务等）：不 set 租户上下文，且不得读取任何租户工具集
        ReactAgent first = cache.agentFor(null);
        ReactAgent second = cache.agentFor(null);

        assertThat(second).isSameAs(first);
        verify(factory, times(1)).create(isNull(), any());
        verify(toolProvider, never()).tenantCallbacks();
    }

    @Test
    void differentTenantsGetDifferentInstances() {
        ReactAgent agentOfTenant1 = agentFor(1L);
        ReactAgent agentOfTenant2 = agentFor(2L);

        assertThat(agentOfTenant2).isNotSameAs(agentOfTenant1);
        verify(factory, times(1)).create(eq(1L), any());
        verify(factory, times(1)).create(eq(2L), any());
    }

    @Test
    void invalidateOnlyRemovesTargetTenant() {
        ReactAgent agent1 = agentFor(1L);
        ReactAgent agent2 = agentFor(2L);

        cache.invalidate(1L);

        TenantContext.setTenantId(1L);
        assertThat(cache.agentFor(1L)).isNotSameAs(agent1);
        TenantContext.setTenantId(2L);
        assertThat(cache.agentFor(2L)).isSameAs(agent2);
    }

    @Test
    void invalidateAllClearsEverything() {
        ReactAgent agent1 = agentFor(1L);

        cache.invalidateAll();

        TenantContext.setTenantId(1L);
        assertThat(cache.agentFor(1L)).isNotSameAs(agent1);
        verify(factory, times(2)).create(eq(1L), any());
    }

    @Test
    void lruEvictsOldestWhenOverCapacity() {
        // 容量 2：访问 1 使其成为最近使用，再插入 3 应驱逐 2（而非 1）
        agentFor(1L);
        agentFor(2L);
        agentFor(1L);
        agentFor(3L);

        agentFor(2L);

        verify(factory, times(4)).create(any(), any());
    }

    @Test
    void agentForRejectsTenantMismatchWithCurrentContext() {
        // 一致性红线：入参与当前线程租户不同源会把 B 的工具集缓存到 A 键下 → 跨租户泄漏
        TenantContext.setTenantId(9L);

        assertThatThrownBy(() -> cache.agentFor(1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不一致");
        verify(factory, never()).create(any(), any());
    }

    @Test
    void tenantCallbacksArePassedToFactory() {
        List<ToolCallback> callbacks = List.of(mock(ToolCallback.class));
        when(toolProvider.tenantCallbacks()).thenReturn(callbacks);

        agentFor(5L);

        verify(factory).create(eq(5L), eq(callbacks));
    }
}
