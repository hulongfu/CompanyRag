package com.company.rag.workflow.dsl;

import java.util.Map;

/** 节点声明：id 在图内唯一；config 语义由各 NodeSpecHandler 自解释 */
public record NodeSpec(String id, String type, String name, Map<String, Object> config) {
}
