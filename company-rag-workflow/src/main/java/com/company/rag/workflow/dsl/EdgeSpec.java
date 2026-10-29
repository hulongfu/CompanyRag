package com.company.rag.workflow.dsl;

/** 边声明：sourceHandle 是分支标签（case_0/else），不是节点 id（设计 §3.3.2） */
public record EdgeSpec(String id, String source, String target, String sourceHandle) {
}
