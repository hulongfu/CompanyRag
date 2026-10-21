package com.company.rag.web.workflow;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.company.rag.common.event.DocumentChunkReadyEvent;
import com.company.rag.document.service.DocumentPublishService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link DocPublishApprovalTrigger} 单元测试（设计 §4.7 自动触发路径）。
 *
 * <p>核心契约：开关关闭直接短路；送审异常<b>绝不外泄</b>——事件同步发布，异常回传到发布点
 * 会把已完成的前置段连带标记为失败。</p>
 */
class DocPublishApprovalTriggerTest {

    private DocPublishSubmitGuard submitGuard;
    private DocPublishApprovalTrigger trigger;

    @BeforeEach
    void setUp() {
        submitGuard = mock(DocPublishSubmitGuard.class);
        trigger = new DocPublishApprovalTrigger(submitGuard);
    }

    private DocumentChunkReadyEvent event() {
        return new DocumentChunkReadyEvent(this, UUID.randomUUID(), 100L, 7L, "a.pdf", "tenant_7");
    }

    @Test
    void approvalDisabled_shortCircuits_withoutTouchingGuard() {
        ReflectionTestUtils.setField(trigger, "approvalEnabled", false);

        trigger.onChunkReady(event());

        verifyNoInteractions(submitGuard);
    }

    @Test
    void approvalEnabled_submitsWithEventCoordinates() {
        ReflectionTestUtils.setField(trigger, "approvalEnabled", true);
        DocumentChunkReadyEvent event = event();
        when(submitGuard.submit(eq(100L), eq(7L), any(UUID.class)))
                .thenReturn(new DocPublishSubmitGuard.SubmitOutcome(
                        true, 1L, 2L, DocumentPublishService.PENDING_APPROVAL));

        trigger.onChunkReady(event);

        verify(submitGuard).submit(100L, 7L, event.getTaskId());
    }

    @Test
    void submitFailure_doesNotPropagateToPublisher() {
        ReflectionTestUtils.setField(trigger, "approvalEnabled", true);
        when(submitGuard.submit(any(), any(), any())).thenThrow(new RuntimeException("graph not compiled"));

        // 前置段已成功，送审失败只能记日志留人工补送，绝不能把异常传回管道
        assertThatCode(() -> trigger.onChunkReady(event())).doesNotThrowAnyException();
    }
}
