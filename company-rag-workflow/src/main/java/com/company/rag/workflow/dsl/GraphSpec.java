package com.company.rag.workflow.dsl;

import java.util.List;

/** JSON DSL 根模型（workflow_definition.spec_json 的映射，Jackson 用无参构造需 @JsonCreator 或字段 final + jackson-databind record 支持） */
public record GraphSpec(List<NodeSpec> nodes, List<EdgeSpec> edges) {
}
