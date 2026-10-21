package com.company.rag.document.pipeline;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 锁死补偿扫描集合的推导依据：崩溃恢复必须扫到 PENDING_APPROVAL（由 publish_status 二次判定去留），
 * 且绝不能扫到 SUCCESS/FAILED。isTerminal() 语义一旦写反，扫描集合会静默出错。
 */
class PipelineStatusTest {

    @Test
    void terminalIsExactlySuccessAndFailed() {
        Set<PipelineStatus> terminal = Arrays.stream(PipelineStatus.values())
                .filter(PipelineStatus::isTerminal)
                .collect(Collectors.toSet());
        assertThat(terminal).containsExactlyInAnyOrder(PipelineStatus.SUCCESS, PipelineStatus.FAILED);
    }

    @Test
    void nonTerminalSetContainsPendingApprovalForCompensationScan() {
        Set<PipelineStatus> nonTerminal = Arrays.stream(PipelineStatus.values())
                .filter(s -> !s.isTerminal())
                .collect(Collectors.toSet());
        assertThat(nonTerminal).containsExactlyInAnyOrder(
                PipelineStatus.PENDING, PipelineStatus.PARSING, PipelineStatus.CHUNKING,
                PipelineStatus.RAG_INGEST, PipelineStatus.PENDING_APPROVAL, PipelineStatus.VECTORIZING);
    }
}
