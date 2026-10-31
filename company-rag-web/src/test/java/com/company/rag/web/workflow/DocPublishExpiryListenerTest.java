package com.company.rag.web.workflow;

import com.company.rag.common.event.ApprovalExpiredEvent;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * Task 16 超时联动监听器（§6.3）。
 *
 * <p>守三件事：回写前必须用事件自带的 schema 恢复租户上下文（否则跨模块调用会落到错误 schema）；
 * markExpired 抛非法迁移异常时不得上抛（否则会中断整轮对账）；
 * 无论成功失败都要清 TenantContext（定时线程复用，残留即跨租户串数据）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocPublishExpiryListenerTest {

    private static final long TENANT = 7L;
    private static final long DOC_ID = 88L;
    private static final long TASK_ID = 55L;
    private static final String SCHEMA = "tenant_7";

    @Mock
    private DocumentPublishService publishService;

    private DocPublishExpiryListener listener;

    @BeforeEach
    void setUp() {
        listener = new DocPublishExpiryListener(publishService);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private ApprovalExpiredEvent event() {
        return new ApprovalExpiredEvent(this, DOC_ID, TENANT, TASK_ID, SCHEMA);
    }

    @Test
    void expiry_writes_back_with_schema_from_event() {
        AtomicReference<String> seenSchema = new AtomicReference<>();
        AtomicReference<Long> seenTenant = new AtomicReference<>();
        doAnswer(inv -> {
            seenSchema.set(TenantContext.getSchema());
            seenTenant.set(TenantContext.getTenantId());
            return null;
        }).when(publishService).markExpired(DOC_ID, TENANT);

        listener.onApprovalExpired(event());

        verify(publishService).markExpired(DOC_ID, TENANT);
        // 上下文必须来自事件字段，而不是发布线程残留
        assertEquals(SCHEMA, seenSchema.get());
        assertEquals(TENANT, seenTenant.get());
    }

    /** 已被人工审批时 markExpired 抛非法迁移：只记日志，绝不上抛中断整轮对账 */
    @Test
    void illegal_transition_is_swallowed() {
        doThrow(new BizException("非法发布态迁移")).when(publishService).markExpired(anyLong(), anyLong());

        assertDoesNotThrow(() -> listener.onApprovalExpired(event()));
    }

    @Test
    void tenant_context_is_cleared_after_success() {
        listener.onApprovalExpired(event());

        assertNull(TenantContext.getSchema(), "回写后必须清理租户上下文");
        assertNull(TenantContext.getTenantId());
    }

    @Test
    void tenant_context_is_cleared_after_failure() {
        doThrow(new BizException("非法发布态迁移")).when(publishService).markExpired(anyLong(), anyLong());

        listener.onApprovalExpired(event());

        assertNull(TenantContext.getSchema(), "异常路径同样必须清理租户上下文");
    }
}
