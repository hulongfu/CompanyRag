package com.company.rag.workflow.engine;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 运行期 jar 探针（非 CI 必跑）：以真实 graph-core 1.1.2.0 复核关键 API 的真实签名与修饰符，
 * 锁定 R1（覆写 getConnection 生效）与 Q5（InterruptionMetadata 取门节点 id 的访问器）。
 *
 * <p>运行：mvn -pl company-rag-workflow test -Dtest=GraphCoreApiProbeTest -DfailIfNoTests=false</p>
 *
 * <p>探针结论（已对运行期 jar 1.1.2.0 实测，下方为真实打印的 "== " 区段节选）：
 * 1. PostgresSaver.getConnection() = protected ✅（R1 覆写依据）
 *      protected java.sql.Connection ...PostgresSaver.getConnection() throws java.sql.SQLException
 * 2. MemorySaver 的 get/put/list/release = public final ✅（覆写 getConnection 即接管全部持久化）
 *      public final ...MemorySaver.get(RunnableConfig)
 *      public final ...MemorySaver.put(RunnableConfig,Checkpoint)
 *      public final ...MemorySaver.list(RunnableConfig)
 *      public final ...MemorySaver.release(RunnableConfig)
 * 3. PostgresSaver(Builder) 构造器 protected，且构造即调 initTable→getConnection（R1 惰性构造依据，已 javap 实证）
 * 4. StateGraph 无参构造存在；addNode(String, AsyncNodeAction)、addEdge(String,String)、
 *    compile(CompileConfig) 存在；END/START 为 public static final String ✅
 * 5. CompileConfig.builder() 存在；Builder.interruptBefore(String[])、interruptsBefore(Collection)、
 *    saverConfig(SaverConfig)、build() 存在 ✅
 *      public ...CompileConfig$Builder.interruptBefore(java.lang.String[])
 *      public ...CompileConfig$Builder.interruptsBefore(java.util.Collection)
 *      public ...CompileConfig$Builder.saverConfig(SaverConfig)
 * 6. SaverConfig.builder()/register(BaseCheckpointSaver)/get() 存在 ✅
 *      public ...SaverConfig.register(BaseCheckpointSaver)
 *      public ...SaverConfig.get()
 * 7. CompiledGraph.invokeAndGetResponse(Map, RunnableConfig) 返回 GraphResponse&lt;NodeOutput&gt;；
 *    GraphResponse.getOutput() 返回 CompletableFuture&lt;E&gt;（阻塞 .get() 取结果）✅
 *      public ...GraphResponse ...CompiledGraph.invokeAndGetResponse(java.util.Map,RunnableConfig)
 *      public java.util.concurrent.CompletableFuture ...GraphResponse.getOutput()
 * 8. RunnableConfig.Builder.threadId(String)/resume()/addStateUpdate(Map)/build() 存在 ✅
 *      public ...RunnableConfig$Builder.threadId(java.lang.String)
 *      public ...RunnableConfig$Builder.resume()
 *      public ...RunnableConfig$Builder.addStateUpdate(java.util.Map)
 * 9. Q5 锁定：InterruptionMetadata extends NodeOutput（public）；门节点 id 经继承的
 *    NodeOutput.node() 直接取回（public String node()），无需 metadata("nodeId")。
 *      public java.lang.String ...NodeOutput.node()
 *    故 resolveInterruptedNode 以 im.node() 为权威来源，必要时回退 resp 元数据。
 * 上述真实签名与计划模板完全一致，无修正；实现据此锁定。
 */
class GraphCoreApiProbeTest {

    private static void probeClass(String className, List<String> interesting) {
        try {
            Class<?> c = Class.forName(className);
            System.out.println("== " + className);
            for (Method m : c.getDeclaredMethods()) {
                String name = m.getName();
                if (interesting == null || interesting.stream().anyMatch(name::contains)) {
                    System.out.println("  " + Modifier.toString(m.getModifiers()) + " " + m);
                }
            }
        } catch (ClassNotFoundException e) {
            System.out.println("== " + className + " NOT FOUND");
        }
    }

    @Test
    void probe() throws Exception {
        // 1. PostgresSaver.getConnection 修饰符
        probeClass("com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver",
                List.of("getConnection", "PostgresSaver"));
        // 2. MemorySaver 持久化方法 final 化
        probeClass("com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver",
                List.of("get", "put", "list", "release"));
        // 3. InterruptionMetadata（Q5）+ 继承的 node()
        probeClass("com.alibaba.cloud.ai.graph.action.InterruptionMetadata",
                List.of("metadata", "toolFeedbacks", "builder"));
        // NodeOutput.node() 是 Q5 权威访问器
        probeClass("com.alibaba.cloud.ai.graph.NodeOutput", List.of("node"));
        // 4. RunnableConfig / Builder（续跑配置）
        probeClass("com.alibaba.cloud.ai.graph.RunnableConfig",
                List.of("interrupt", "isInterrupted", "withResume", "metadata"));
        probeClass("com.alibaba.cloud.ai.graph.RunnableConfig$Builder",
                List.of("threadId", "resume", "addStateUpdate", "build"));
        // 5. StateGraph
        probeClass("com.alibaba.cloud.ai.graph.StateGraph",
                List.of("addNode", "addEdge", "compile", "END", "START"));
        // 6. CompileConfig / Builder
        probeClass("com.alibaba.cloud.ai.graph.CompileConfig$Builder",
                List.of("interruptBefore", "interruptsBefore", "saverConfig", "build"));
        // 7. SaverConfig
        probeClass("com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig",
                List.of("register", "get", "builder"));
        // 8. CompiledGraph.invokeAndGetResponse + GraphResponse.getOutput
        probeClass("com.alibaba.cloud.ai.graph.CompiledGraph", List.of("invokeAndGetResponse"));
        probeClass("com.alibaba.cloud.ai.graph.GraphResponse", List.of("getOutput"));

        // ---- 关键断言（仅校验与实现强相关的真实签名，避免回归）----
        assertGetConnectionProtected();
        assertMemorySaverMethodsFinal();
        assertInterruptionMetadataHasNode();
        assertRunnableConfigBuilderHasResume();
        assertCompiledGraphInvokeSignature();
    }

    private void assertGetConnectionProtected() throws Exception {
        Method m = Class.forName("com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver")
                .getDeclaredMethod("getConnection");
        assertTrue(Modifier.isProtected(m.getModifiers()), "PostgresSaver.getConnection 必须 protected");
    }

    private void assertMemorySaverMethodsFinal() throws Exception {
        Class<?> c = Class.forName("com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver");
        for (String n : new String[]{"get", "put", "list", "release"}) {
            Method found = null;
            for (Method mm : c.getDeclaredMethods()) {
                if (mm.getName().equals(n)) { found = mm; break; }
            }
            assertNotNull(found, "MemorySaver." + n + " 应存在");
            assertTrue(Modifier.isFinal(found.getModifiers()), "MemorySaver." + n + " 必须 final");
        }
    }

    private void assertInterruptionMetadataHasNode() throws Exception {
        // Q5：门节点 id 经继承的 NodeOutput.node() 取回
        Method node = Class.forName("com.alibaba.cloud.ai.graph.NodeOutput").getMethod("node");
        assertTrue(Modifier.isPublic(node.getModifiers()));
        assertEquals(String.class, node.getReturnType(), "NodeOutput.node() 必须返回 String");

        // 继承方向必须写对：InterruptionMetadata extends NodeOutput，
        // 故 NodeOutput.isAssignableFrom(InterruptionMetadata) 为 true。
        // 反向（InterruptionMetadata.isAssignableFrom(NodeOutput)）恒为 false，
        // 早前版本用 `|| true` 掩盖了这个方向错误，使该断言不构成任何约束。
        Class<?> interruptionMetadata = com.alibaba.cloud.ai.graph.action.InterruptionMetadata.class;
        assertTrue(com.alibaba.cloud.ai.graph.NodeOutput.class.isAssignableFrom(interruptionMetadata),
                "InterruptionMetadata 必须继承 NodeOutput，否则拿不到门节点 id");

        // 门节点 id 依赖「继承而来」，若框架改为在子类里自行声明 node()，
        // 取值语义可能变化，故显式断言它没有在子类中重复声明。
        for (Method m : interruptionMetadata.getDeclaredMethods()) {
            assertFalse(m.getName().equals("node"),
                    "InterruptionMetadata 不应自行声明 node()，应继承 NodeOutput.node()");
        }
    }

    private void assertRunnableConfigBuilderHasResume() throws Exception {
        Class<?> b = Class.forName("com.alibaba.cloud.ai.graph.RunnableConfig$Builder");
        List<String> names = new ArrayList<>();
        for (Method m : b.getDeclaredMethods()) names.add(m.getName());
        assertTrue(names.contains("threadId"));
        assertTrue(names.contains("resume"));
        assertTrue(names.contains("addStateUpdate"));
        assertTrue(names.contains("build"));
    }

    private void assertCompiledGraphInvokeSignature() throws Exception {
        Method m = Class.forName("com.alibaba.cloud.ai.graph.CompiledGraph")
                .getMethod("invokeAndGetResponse", java.util.Map.class,
                        com.alibaba.cloud.ai.graph.RunnableConfig.class);
        assertEquals(com.alibaba.cloud.ai.graph.GraphResponse.class, m.getReturnType());
        Method out = com.alibaba.cloud.ai.graph.GraphResponse.class.getMethod("getOutput");
        assertEquals(java.util.concurrent.CompletableFuture.class, out.getReturnType());
    }
}
