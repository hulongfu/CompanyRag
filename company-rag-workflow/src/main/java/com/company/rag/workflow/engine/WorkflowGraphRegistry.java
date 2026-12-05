package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.common.event.WorkflowDefinitionChangedEvent;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.db.TenantAwareDataSource;
import org.springframework.context.event.EventListener;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

        /**
         * 节点 -> 审批分组 id。默认空 Map：内置 Java 图不配分组，走 {@link #nodeRoles()} 原路径，
         * 行为逐字不变（spec G5）。
         */
        default Map<String, Long> nodeApproverGroups() {
            return Map.of();
        }

        /** 条件边：运行时按 routeKey 的 state 值在 routes（handle→目标节点 id）中选路。默认空。 */
        default List<ConditionalEdge> conditionalEdges() {
            return List.of();
        }
    }

    /** 条件边：routes 是 handle→目标节点 id（不是 identity，设计 §3.3.2）；end 目标已由编译器换成 StateGraph.END */
    public static class ConditionalEdge {
        public final String from;
        /** state 键，约定 _route_<nodeId>，其值是分支 handle */
        public final String routeKey;
        public final Map<String, String> routes;
        /** routes 为空或路由值不在 routes 里时使用（源节点首条出边 target，运行期防御） */
        public final String fallbackTarget;

        public ConditionalEdge(String from, String routeKey, Map<String, String> routes, String fallbackTarget) {
            this.from = from;
            this.routeKey = routeKey;
            this.routes = routes;
            this.fallbackTarget = fallbackTarget;
        }
    }

    /**
     * 查询节点的审批角色（遗留②）：图定义显式声明优先，缺省 {@code manager}。
     * 供创建审批任务时确定 approverRole，与审批时的角色校验形成闭环。
     * <p>查找顺序：内置 defs（全局命名空间）→ 当前租户的租户级 def（DSL）→ 缺省 manager。</p>
     */
    public String approverRoleOf(String graphId, String nodeId) {
        GraphDef def = defs.get(graphId);
        if (def == null) {
            Long tenantId = TenantContext.getTenantId();
            if (tenantId != null) {
                def = tenantDefs.get(cacheKey(graphId, tenantId));
            }
        }
        if (def == null) {
            return "manager";
        }
        return def.nodeRoles().getOrDefault(nodeId, "manager");
    }

    /**
     * interrupt 节点的审批分组 id；未配置返回 {@code null}（表示该节点走角色审批）。
     *
     * <p>与 {@link #approverRoleOf} 的缺省语义<b>刻意不同</b>：后者缺省返回 {@code "manager"}
     * （已知不一致，spec §1.3 本次不修），本方法必须能表达「没配分组」，
     * 否则建单侧无法判定该走哪个分支。查找顺序与 approverRoleOf 一致：内置 defs → 租户级 def。</p>
     */
    public Long approverGroupOf(String graphId, String nodeId) {
        GraphDef def = defs.get(graphId);
        if (def == null) {
            Long tenantId = TenantContext.getTenantId();
            if (tenantId != null) {
                def = tenantDefs.get(cacheKey(graphId, tenantId));
            }
        }
        if (def == null) {
            return null;
        }
        return def.nodeApproverGroups().get(nodeId);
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

    /** 租户级（DSL）图定义：defs 是全局命名空间，租户定义绝不能放进去（同 graphId 不同租户内容不同） */
    private final Map<String, GraphDef> tenantDefs = new ConcurrentHashMap<>();

    /** DSL 定义的按租户兜底加载器（workflow 内部实现，setter 注入防与 @Bean 的构造环；可缺省）。
     *  volatile：setDefSource 在容器装配期写、请求线程经 compile 读，显式保证可见性。 */
    private volatile GraphDefSource defSource;

    public WorkflowGraphRegistry(DataSource delegateDataSource) {
        this.delegateDataSource = delegateDataSource;
    }

    public void register(GraphDef def) {
        defs.put(def.graphId(), def);
    }

    /** graphId 是否存在 Java 代码注册的内置图（撞内置名检查用，不含 DSL 定义） */
    public boolean hasDef(String graphId) {
        return defs.containsKey(graphId);
    }

    public void setDefSource(GraphDefSource defSource) {
        this.defSource = defSource;
    }

    /** 定义变更后清该 graphId 下所有租户的编译缓存与租户级 def（内置 defs 不动）。低频操作，全租户清一次可接受。 */
    public void invalidate(String graphId) {
        String prefix = graphId + "::";
        cache.keySet().removeIf(k -> k.startsWith(prefix));
        saverCache.keySet().removeIf(k -> k.startsWith(prefix));
        tenantDefs.keySet().removeIf(k -> k.startsWith(prefix));
    }

    @EventListener
    public void onDefinitionChanged(WorkflowDefinitionChangedEvent event) {
        invalidate(event.getGraphId());
    }

    /** SPI：按当前线程租户从 DB 加载 DSL 图定义（DynamicGraphDefSource 实现） */
    public interface GraphDefSource {
        Optional<GraphDef> load(String graphId);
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
        // 三级取 def：内置 defs（全局）→ 当前 (graphId,tenant) 的租户级缓存 → defSource 按租户加载。
        // 失败不落缓存由 computeIfAbsent 天然保证（抛异常则 cache 不写入）。
        GraphDef def = defs.get(graphId);
        if (def == null) {
            def = tenantDefs.get(key);
        }
        if (def == null && defSource != null) {
            def = defSource.load(graphId).orElse(null);
            if (def != null) {
                tenantDefs.put(key, def);
            }
        }
        if (def == null) {
            throw new IllegalStateException("unknown graphId (no java def, no db def for current tenant): " + graphId);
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
            // 条件边：edge action 必须返回 routes 的 key（handle），返回 target 会撞框架 missingNodeInEdgeMapping
            for (ConditionalEdge ce : def.conditionalEdges()) {
                String fallbackRoute = fallbackRouteOf(ce);
                sg.addConditionalEdges(ce.from,
                        AsyncEdgeAction.edge_async(s ->
                                s.value(ce.routeKey)
                                        .map(String::valueOf)
                                        // 未知 handle 回落兜底分支，防 mapping 缺键抛框架异常（运行期防御）
                                        .filter(v -> ce.routes.containsKey(v))
                                        .orElse(fallbackRoute)),
                        ce.routes);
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

    /**
     * 把兜底目标节点反查成对应 handle：edge action 的返回值必须是 routes 的 key，返回 target 会让框架
     * 在 mapping 里查不到而抛 missingNodeInEdgeMapping。routes 为空时无分支可走，直接返回原值。
     */
    private static String fallbackRouteOf(ConditionalEdge ce) {
        if (ce.routes == null || ce.routes.isEmpty()) {
            return ce.fallbackTarget;
        }
        // 兜底 target 不在任何 route 上 = 定义损坏，静默选任意分支会错路，宁可拒绝编译
        return ce.routes.entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue().equals(ce.fallbackTarget))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "conditional edge from=" + ce.from + " fallbackTarget=" + ce.fallbackTarget
                                + " not found in routes " + ce.routes));
    }
}
