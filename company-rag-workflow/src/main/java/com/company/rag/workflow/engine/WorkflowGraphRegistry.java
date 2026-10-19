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
 * 图注册表：按 graphId 缓存 CompiledGraph 单例（S1'）。
 * 惰性构造 saver（R1）：首个有 TenantContext 的 start 才构造 TenantAwarePostgresSaver 并 compile。
 * 同一 saver 实例随 CompiledGraph 固化，start/resume 复用（保证 checkpoint 读写一致）。
 */
public class WorkflowGraphRegistry {

    /** 图定义提供者：调用方注册 graphId -> (节点列表, 边列表, interruptBefore节点列表) */
    public interface GraphDef {
        String graphId();

        List<NodeAction> nodes();

        List<Edge> edges();

        List<String> interruptBeforeNodes();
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
    /** saver 与 CompiledGraph 同键缓存：构造时一并放入，供建表与（集成测试）跨租户隔离断言复用 */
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

    /** 取或惰性编译（必须在有 TenantContext 的线程调用，R1）。编译同时把 saver 存入 saverCache。 */
    public CompiledGraph getOrCompile(String graphId) {
        return cache.computeIfAbsent(graphId, this::compile);
    }

    /** 取与 graphId 绑定的 saver 单例（S1'：与 getOrCompile 同一实例）。 */
    public TenantAwarePostgresSaver getSaver(String graphId) {
        return saverCache.get(graphId);
    }

    private CompiledGraph compile(String graphId) {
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
            // 与 CompiledGraph 同键固化 saver，保证 start/resume 复用同一实例（S1'）
            saverCache.put(graphId, saver);
            return cg;
        } catch (Exception e) {
            throw new IllegalStateException("compile workflow graph failed: " + graphId, e);
        }
    }
}
