package com.company.rag.workflow.dsl;

import com.company.rag.workflow.engine.NodeAction;

/**
 * 节点类型处理器 SPI：workflow 模块注册能力无关类型（start/end/interrupt/llm/condition/http/template/setvar），
 * web 模块注册依赖 rag 能力的类型（knowledge/tool/agent）。
 * JsonGraphCompiler 按 type 分发；缺 handler 由 GraphSpecValidator 在保存期拦截，执行期只做兜底。
 */
public interface NodeSpecHandler {

    /** DSL 里的 type 字面量，全局唯一 */
    String type();

    /**
     * 把节点声明编译为图节点动作。
     * 实现方拿到的 state 已含租户快照，返回的 Map 会被框架按 KeyStrategy 合并进全局 state。
     */
    NodeAction compile(NodeSpec spec, HandlerContext ctx);
}
