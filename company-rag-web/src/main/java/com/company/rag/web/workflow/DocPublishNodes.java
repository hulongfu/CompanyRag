package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.common.exception.BizException;

import java.util.UUID;

/**
 * 文档发布审批图的节点常量与 state 读取工具。
 */
final class DocPublishNodes {

    /** 审批门节点：本身无业务动作，仅作为 interruptBefore 的挂起点 */
    static final String GATE = "approvalGate";
    /** 生效节点：按审批决策分派 REJECTED 或投递后置向量化 */
    static final String APPLY = "applyResult";

    private DocPublishNodes() {
    }

    /** 从 state 取文档 ID；缺失或类型非法直接失败（initState 由业务方构造，属调用契约） */
    static Long requireDocumentId(OverAllState state) {
        Object raw = state.data().get(DocPublishKeys.DOCUMENT_ID);
        if (raw == null) {
            throw new BizException("workflow state missing documentId");
        }
        try {
            return Long.valueOf(String.valueOf(raw));
        } catch (NumberFormatException e) {
            throw new BizException("invalid documentId in workflow state: " + raw);
        }
    }

    /**
     * 从 state 取管道任务 ID。缺失即 fail-closed：没有 taskId 无法续跑后置向量化，
     * 若静默返回会让文档永远停在 PUBLISHING 且无补偿线索。
     */
    static UUID requireTaskId(OverAllState state) {
        Object raw = state.data().get(DocPublishKeys.TASK_ID);
        if (raw == null) {
            throw new BizException("workflow state missing pipelineTaskId");
        }
        try {
            return UUID.fromString(String.valueOf(raw));
        } catch (IllegalArgumentException e) {
            throw new BizException("invalid pipelineTaskId in workflow state: " + raw);
        }
    }
}
