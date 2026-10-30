package com.company.rag.workflow.dsl;

import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 兜底加载器的失败面必须收敛成 empty：这里查不到/查坏了，都不能让 registry 拿到别的租户的定义，
 * 也不能把异常抛穿到 resume 链路上（registry 会统一转成 unknown graphId）。
 */
class DynamicGraphDefSourceTest {

    private final WorkflowDefinitionMapper mapper = mock(WorkflowDefinitionMapper.class);
    private final DynamicGraphDefSource source = new DynamicGraphDefSource(
            mapper,
            new JsonGraphCompiler(List.of(new com.company.rag.workflow.dsl.handler.StartNodeHandler(),
                    new com.company.rag.workflow.dsl.handler.EndNodeHandler())),
            new ObjectMapper());

    private static WorkflowDefinition definition(String status, String specJson) {
        WorkflowDefinition def = new WorkflowDefinition();
        def.setStatus(status);
        def.setSpecJson(specJson);
        return def;
    }

    private static final String VALID_SPEC = """
            {"nodes":[{"id":"start_1","type":"start"},{"id":"end_1","type":"end","config":{"outputVariable":"start_1_output"}}],
             "edges":[{"id":"e1","source":"start_1","target":"end_1"}]}
            """;

    @Test
    void loadsEnabledDefinitionIntoGraphDef() {
        when(mapper.selectByGraphId("wf-a")).thenReturn(definition("ENABLED", VALID_SPEC));

        Optional<WorkflowGraphRegistry.GraphDef> loaded = source.load("wf-a");

        assertThat(loaded).isPresent();
        assertThat(loaded.get().graphId()).isEqualTo("wf-a");
        assertThat(loaded.get().nodes()).extracting(NodeAction::nodeId).containsExactly("start_1", "end_1");
    }

    /** DISABLED 定义即使 graph_id 命中也不许再跑（停用即止血）。 */
    @Test
    void skipsDisabledDefinition() {
        when(mapper.selectByGraphId("wf-off")).thenReturn(definition("DISABLED", VALID_SPEC));

        assertThat(source.load("wf-off")).isEmpty();
    }

    /** 脏 spec_json / DB 异常一律 empty：异常抛穿会让 resume 报错误导成执行失败而非定义缺失。 */
    @Test
    void swallowsBrokenSpecAndDbFailure() {
        when(mapper.selectByGraphId("wf-bad")).thenReturn(definition("ENABLED", "{not-json"));
        assertThat(source.load("wf-bad")).isEmpty();

        when(mapper.selectByGraphId("wf-missing")).thenReturn(null);
        assertThat(source.load("wf-missing")).isEmpty();

        when(mapper.selectByGraphId(anyString())).thenThrow(new IllegalStateException("db down"));
        assertThat(source.load("wf-boom")).isEmpty();
    }
}
