package com.company.rag.web.workflow.handler;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.rag.model.RagQuery;
import com.company.rag.rag.model.RagResult;
import com.company.rag.rag.service.RagSearchService;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * knowledge 节点：检索必须显式带租户（RagQuery.tenantId），入参模板经变量渲染，
 * 命中片段合并成纯文本写 &lt;nodeId&gt;_output 供下游 llm 引用。
 */
class KnowledgeNodeHandlerTest {

    private final RagSearchService ragSearchService = mock(RagSearchService.class);
    private final KnowledgeNodeHandler handler = new KnowledgeNodeHandler(ragSearchService);
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    @AfterEach
    void tearDown() {
        com.company.rag.tenant.context.TenantContext.clear();
    }

    @Test
    void typeIsKnowledge() {
        assertThat(handler.type()).isEqualTo("knowledge");
    }

    @Test
    void rendersQueryWithTenantAndTopKAndWritesJoinedChunksToNodeOutput() throws Exception {
        when(ragSearchService.retrieve(any())).thenReturn(
                List.of(chunk("片段一"), chunk("片段二")));

        NodeAction action = handler.compile(
                new NodeSpec("kb_1", "knowledge", "检索",
                        Map.of("query", "关于 {{input.topic}} 的规定", "topK", 3)), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(42L, "tenant_42"));
        state.put("input", Map.of("topic", "报销"));

        Map<String, Object> out = action.apply(new OverAllState(state));

        ArgumentCaptor<RagQuery> captor = ArgumentCaptor.forClass(RagQuery.class);
        verify(ragSearchService).retrieve(captor.capture());
        // 租户必须由执行线程快照显式补进 query，否则 retrieve 的租户过滤失效
        assertThat(captor.getValue().getTenantId()).isEqualTo(42L);
        assertThat(captor.getValue().getQuery()).isEqualTo("关于 报销 的规定");
        assertThat(captor.getValue().getTopK()).isEqualTo(3);
        assertThat(out).containsEntry("kb_1" + WorkflowKeys.OUTPUT_SUFFIX, "片段一\n---\n片段二");
    }

    @Test
    void missingConfigFallsBackToEmptyQueryWithoutThrowing() throws Exception {
        when(ragSearchService.retrieve(any())).thenReturn(List.of());
        NodeAction action = handler.compile(new NodeSpec("kb_2", "knowledge", "检索", null), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(42L, "tenant_42"));

        Map<String, Object> out = action.apply(new OverAllState(state));
        ArgumentCaptor<RagQuery> captor = ArgumentCaptor.forClass(RagQuery.class);
        verify(ragSearchService).retrieve(captor.capture());
        assertThat(captor.getValue().getQuery()).isEmpty();
        assertThat(captor.getValue().getTopK()).isEqualTo(5);
        assertThat(out).containsEntry("kb_2" + WorkflowKeys.OUTPUT_SUFFIX, "");
    }

    private static RagResult.ChunkResult chunk(String content) {
        RagResult.ChunkResult c = new RagResult.ChunkResult();
        c.setContent(content);
        return c;
    }
}
