package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.tenant.context.TenantContext;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 图注册表：按 <b>(graphId, tenantId)</b> 缓存 CompiledGraph + Saver 单例（S1' 修订版）。
 * <p>惰性构造 saver（R1）：首个有 TenantContext 的 start 才构造 TenantAwarePostgresSaver 并 compile。
 * 键含 tenantId 是<b>正确性要求</b>：{@code MemorySaver._checkpointsByThread} 为 final、不可覆写的
 * 进程内缓存，跨租户共享 saver 会串读 checkpoint（集成测试红线实证）。
 * 同一 (graphId, tenantId) 内 start/resume 复用同一 saver（保证 checkpoint 读写一致）。</p>
 */
public class WorkflowGraphRegistry {

    /** 图定义提供者：调用方注册 graphId -> (节点列表, 边列表, interruptBefore节点列表) */
    public interface GraphDef {
        String graphId();

        List<NodeAction> nodes();

        List<Edge> edges();

        List<String> interruptBeforeNodes();

        /** 节点 -> 审批角色（遗留②：审批任务 approverRole 的来源；缺省 manager）。 */
        default Map<String, String> nodeRoles() {
            return Map.of();
        }
    }

    /**
     * 查询节点的审批角色（遗留②）：图定义显式声明优先，缺省 {@code manager}。
     * 供创建审批任务时确定 approverRole，与审批时的角色校验形成闭环。
     */
    public String approverRoleOf(String graphId, String nodeId) {
        GraphDef def = defs.get(graphId);
        if (def == null) {
            return "manager";
        }
        return def.nodeRoles().getOrDefault(nodeId, "manager");
    }

    public static class Edge {
        public final String from, to;

        public Edge(String from, String to) {
            this.from = from;
            this.to = to;
        }
    }

    private final DataSource delegateDataSource;
    private final Map<String, GraphDef> defs = new ConcurrentHashMap<>();
    private final Map<String, CompiledGraph> cache = new ConcurrentHashMap<>();
    /** saver 与 CompiledGraph 同键缓存：构造时一并放入，供建表与（集成测试）跨租户隔离断言复用。
     *  <p>键含 tenantId：{@code MemorySaver._checkpointsByThread} 为 final、不可覆写的进程内内存缓存，
     *  单实例共享会跨租户串读（红线失败实证）；故按 (graphId, tenantId) 分 saver 实例，各租户内存缓存天然隔离。</p> */
    private final Map<String, TenantAwarePostgresSaver> saverCache = new ConcurrentHashMap<>();

    public WorkflowGraphRegistry(DataSource delegateDataSource) {
        this.delegateDataSource = delegateDataSource;
    }

    public void register(GraphDef def) {
        defs.put(def.graphId(), def);
    }

    public int cachedGraphCount() {
        return cache.size();
    }

    /** 取或惰性编译（必须在有 TenantContext 的线程调用，R1）。按 (graphId, tenantId) 缓存，
     *  保证同一租户 start/resume 复用同一 CompiledGraph + saver（S1'），不同租户各自独立实例。 */
    public CompiledGraph getOrCompile(String graphId) {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("tenantId required to compile workflow graph (R1): " + graphId);
        }
        String key = cacheKey(graphId, tenantId);
        return cache.computeIfAbsent(key, k -> compile(graphId, key));
    }

    /** 取与 (graphId, 当前租户) 绑定的 saver 单例（S1'：与 getOrCompile 同一实例）。无租户上下文返回 null。 */
    public TenantAwarePostgresSaver getSaver(String graphId) {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            return null;
        }
        return saverCache.get(cacheKey(graphId, tenantId));
    }

    private static String cacheKey(String graphId, Long tenantId) {
        return graphId + "::" + tenantId;
    }

    private CompiledGraph compile(String graphId, String key) {
        GraphDef def = defs.get(graphId);
        if (def == null) {
            throw new IllegalArgumentException("unknown graphId: " + graphId);
        }
        try {
            // R1：构造需在已有 TenantContext 的线程；TenantAwareDataSource 按当前租户动态路由
            TenantAwareDataSource tds = new TenantAwareDataSource(delegateDataSource);
            PostgresSaver.Builder b = (PostgresSaver.Builder) PostgresSaver.builder()
                    .stateSerializer(new WorkflowStateSerializer())
                    .createTables(false);
            TenantAwarePostgresSaver saver = TenantAwarePostgresSaver.create(b, tds);

            StateGraph sg = new StateGraph();
            for (NodeAction a : def.nodes()) {
                sg.addNode(a.nodeId(), a.asAsync());
            }
            for (Edge e : def.edges()) {
                sg.addEdge(e.from, e.to);
            }
            CompileConfig cfg = CompileConfig.builder()
                    .interruptBefore(def.interruptBeforeNodes().toArray(new String[0]))
                    .saverConfig(SaverConfig.builder().register(saver).build())
                    .build();
            CompiledGraph cg = sg.compile(cfg);
            // 与 CompiledGraph 同键固化 saver，保证同租户 start/resume 复用同一实例（S1'）
            saverCache.put(key, saver);
            return cg;
        } catch (Exception e) {
            throw new IllegalStateException("compile workflow graph failed: " + graphId, e);
        }
    }
}
