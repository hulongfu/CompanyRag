package com.company.rag.workflow.engine;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 图定义注册表（M1 占位，M2 充实 saver 绑定与惰性编译）。
 * 设计约束（S1'）：每个 graphId 对应一个 CompiledGraph 单例，保证 start/resume 复用同一 saver。
 */
public class WorkflowGraphRegistry {

    private final ConcurrentHashMap<String, Object> cache = new ConcurrentHashMap<>();

    public int cachedGraphCount() {
        return cache.size();
    }
}
