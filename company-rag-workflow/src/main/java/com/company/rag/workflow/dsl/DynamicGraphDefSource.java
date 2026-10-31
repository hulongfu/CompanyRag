package com.company.rag.workflow.dsl;

import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * DSL 定义的按租户兜底加载器：resume 可能发生在定义未预热的新进程/新租户键上，
 * compile() 未命中内置与租户缓存时经此从 DB 读取并编译（RLS 天然限定当前租户）。
 * 任何异常返回 empty，由 registry 抛 unknown graphId——绝不回落他租户定义。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DynamicGraphDefSource implements WorkflowGraphRegistry.GraphDefSource {

    private final WorkflowDefinitionMapper definitionMapper;
    private final JsonGraphCompiler compiler;
    private final ObjectMapper objectMapper;

    @Override
    public Optional<WorkflowGraphRegistry.GraphDef> load(String graphId) {
        try {
            var def = definitionMapper.selectByGraphId(graphId);
            if (def == null || !"ENABLED".equals(def.getStatus())) {
                return Optional.empty();
            }
            GraphSpec spec = objectMapper.readValue(def.getSpecJson(), GraphSpec.class);
            return Optional.of(compiler.compile(graphId, spec));
        } catch (Exception e) {
            log.warn("[workflow-def] 按租户加载 DSL 定义失败 | graphId={} | err={}", graphId, e.toString());
            return Optional.empty();
        }
    }
}
