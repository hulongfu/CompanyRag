package com.company.rag.web.workflow.handler;

import com.company.rag.rag.model.RagQuery;
import com.company.rag.rag.service.RagSearchService;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * knowledge 节点：按渲染后的 query 做租户内检索，命中片段以分隔线拼成纯文本写
 * &lt;nodeId&gt;_output，供下游 llm/agent 节点直接引用。
 *
 * <p>约束一：{@code RagQuery.tenantId} 必须显式 set——retrieve 的租户过滤完全依赖该字段，
 * 漏 set 等于把检索范围交给下游默认值。约束二：执行线程已有租户快照（{@code ctx.wrap}
 * 经 TenantAwareNodeAction 从 state 恢复），所以这里直接读 TenantContext 取值是安全的，
 * 但取的是「本实例 start 时捕获的租户」，不是编译期租户。</p>
 */
@Component
@RequiredArgsConstructor
public class KnowledgeNodeHandler implements NodeSpecHandler {

    private static final int DEFAULT_TOP_K = 5;

    private final RagSearchService ragSearchService;

    @Override
    public String type() {
        return "knowledge";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        Object queryRaw = spec.config() == null ? null : spec.config().get("query");
        String queryTemplate = queryRaw == null ? "" : String.valueOf(queryRaw);
        Object topK = spec.config() == null ? null : spec.config().getOrDefault("topK", DEFAULT_TOP_K);
        return ctx.wrap(spec, state -> {
            RagQuery query = new RagQuery();
            query.setTenantId(com.company.rag.tenant.context.TenantContext.getTenantId());
            query.setQuery(ctx.resolver().resolveText(state, queryTemplate));
            query.setTopK(topK instanceof Number n ? n.intValue() : DEFAULT_TOP_K);
            String joined = ragSearchService.retrieve(query).stream()
                    .map(c -> c.getContent())
                    .collect(Collectors.joining("\n---\n"));
            return Map.of(spec.id() + WorkflowKeys.OUTPUT_SUFFIX, joined);
        });
    }
}
