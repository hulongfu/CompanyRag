package com.company.rag.agent.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.agent.tool.TenantToolCallbackProvider;
import com.company.rag.tenant.context.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 租户 ReactAgent 实例缓存：以租户为键的有界 LRU。
 *
 * <p>用 {@code LinkedHashMap(accessOrder=true)} 实现 LRU，上限默认 64
 * （配置项 {@code rag.agent.tenant-cache.max-entries}）。租户数远小于该值，
 * 超限只会驱逐最久未用实例、多付一次重建成本，无正确性影响。
 *
 * <p>取实例、失效、驱逐都是低频操作，用 {@code synchronized} 保护即可；
 * 真正的并发瓶颈在模型调用，不值得为此引入并发容器的复杂度。
 * 注意 {@code accessOrder=true} 的 get 也会改结构，因此读路径同样必须在锁内。
 */
@Slf4j
@Component
public class TenantAgentCache implements TenantReactAgentProvider {

    /** 无租户默认实例的键：不能用 null 作键位语义，避免与「未知租户」混淆 */
    private static final Long DEFAULT_KEY = -1L;

    private final AgentFactory agentFactory;

    private final TenantToolCallbackProvider tenantToolCallbackProvider;

    private final Map<Long, ReactAgent> cache;

    public TenantAgentCache(
            AgentFactory agentFactory,
            TenantToolCallbackProvider tenantToolCallbackProvider,
            @Value("${rag.agent.tenant-cache.max-entries:64}") int maxEntries) {
        this.agentFactory = agentFactory;
        this.tenantToolCallbackProvider = tenantToolCallbackProvider;
        // accessOrder=true：每次访问把条目移到队尾，队首即最久未用
        this.cache = new LinkedHashMap<Long, ReactAgent>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, ReactAgent> eldest) {
                boolean evict = size() > maxEntries;
                if (evict) {
                    log.info("[tenant-agent] LRU 驱逐租户 Agent 实例 | tenantKey={}", eldest.getKey());
                }
                return evict;
            }
        };
    }

    @Override
    public ReactAgent agentFor(Long tenantId) {
        // 一致性红线守卫（安全边界，勿删）：租户专属工具集由 TenantToolCallbackProvider
        // 读「当前线程」的 TenantContext 得到。若入参 tenantId 与上下文不同源，
        // 例如在 A 租户上下文的线程上调用 agentFor(B)，就会把 B 的工具集缓存到 A 的键下，
        // 后续 A 的请求命中该实例即可调用到 B 的工作流 —— 跨租户泄漏。
        // 因此两者必须同源，不一致时当场失败，而不是静默产出错误实例。
        Long currentTenantId = TenantContext.getTenantId();
        if (tenantId != null && !tenantId.equals(currentTenantId)) {
            throw new IllegalStateException("agentFor 入参与当前租户上下文不一致，拒绝构建租户 Agent 实例"
                    + "（跨租户工具泄漏风险）| tenantId=" + tenantId + " | current=" + currentTenantId);
        }

        Long key = tenantId == null ? DEFAULT_KEY : tenantId;
        synchronized (cache) {
            return cache.computeIfAbsent(key, k -> {
                // 无租户入口（后台任务、系统任务）不暴露任何租户工作流，只保留共享工具
                List<ToolCallback> tenantCallbacks = tenantId == null
                        ? List.of()
                        : tenantToolCallbackProvider.tenantCallbacks();
                log.info("[tenant-agent] 构建租户 Agent 实例 | tenantId={} | 专属工具数={}",
                        tenantId, tenantCallbacks.size());
                return agentFactory.create(tenantId, tenantCallbacks);
            });
        }
    }

    @Override
    public void invalidate(Long tenantId) {
        if (tenantId == null) {
            return;
        }
        synchronized (cache) {
            cache.remove(tenantId);
        }
        log.info("[tenant-agent] 失效租户 Agent 实例 | tenantId={}", tenantId);
    }

    @Override
    public void invalidateAll() {
        synchronized (cache) {
            cache.clear();
        }
        log.info("[tenant-agent] 失效全部租户 Agent 实例（共享工具集变更等全局事件）");
    }
}
