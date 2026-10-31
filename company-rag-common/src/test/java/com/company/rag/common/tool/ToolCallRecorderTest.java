package com.company.rag.common.tool;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ToolCallRecorderTest {

    private ToolCallRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new ToolCallRecorder();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void recordStart_getsTraceIdFromMdc() {
        MDC.put("traceId", "trace-1");
        long start = recorder.recordStart("testTool", Map.of("key", "value"));
        assertTrue(start > 0);
    }

    @Test
    void recordStart_logsRedactedInput_neverRawSecret() {
        Logger logger = (Logger) LoggerFactory.getLogger(ToolCallRecorder.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            // 密钥刻意落在 50 字符截断窗口内：否则旧代码靠截断也能"通过"，测试失去判别力
            recorder.recordStart("execute", Map.of("command", "auth: Bearer sk-abcdefgh12345678"));
        } finally {
            logger.detachAppender(appender);
        }

        String logged = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertFalse(logged.contains("sk-abcdefgh12345678"), "INFO 日志禁止出现密钥原文");
        assertTrue(logged.contains("auth"), "命令意图仍应可见，便于排查");
    }

    @Test
    void recordStart_withNullArgs_returnsPositiveStart() {
        MDC.put("traceId", "trace-1");
        long start = recorder.recordStart("testTool", null);
        assertTrue(start > 0);
    }

    @Test
    void recordEnd_aggregatesRecordWithMdcTraceId() {
        MDC.put("traceId", "trace-1");
        long start = recorder.recordStart("testTool", Map.of("k", "v"));
        recorder.recordEnd("testTool", start, "success");

        List<ToolCallRecord> records = recorder.getAndClearRecords();
        assertEquals(1, records.size());
        ToolCallRecord rec = records.get(0);
        assertEquals("trace-1", rec.getTraceId());
        assertEquals("testTool", rec.getToolName());
        assertEquals("success", rec.getStatus());
    }

    @Test
    void recordEnd_withErrorMessage_recordsWarn() {
        MDC.put("traceId", "trace-2");
        long start = recorder.recordStart("testTool", null);
        recorder.recordEnd("testTool", start, "failed", "boom");

        List<ToolCallRecord> records = recorder.getAndClearRecords();
        assertEquals(1, records.size());
        assertEquals("boom", records.get(0).getErrorMessage());
        assertEquals("failed", records.get(0).getStatus());
    }

    @Test
    void getAndClearRecords_clearsAfterRetrieve() {
        MDC.put("traceId", "trace-3");
        long start = recorder.recordStart("testTool", null);
        recorder.recordEnd("testTool", start, "success");

        List<ToolCallRecord> first = recorder.getAndClearRecords();
        assertEquals(1, first.size());
        assertTrue(recorder.getAndClearRecords().isEmpty());
    }

    @Test
    void getAndClearRecords_noMdcReturnsEmpty() {
        assertTrue(recorder.getAndClearRecords().isEmpty());
    }

    @Test
    void recordEnd_setsOutputSummary() {
        ToolCallRecorder recorder = new ToolCallRecorder();
        long start = recorder.recordStart("searchKnowledgeBase", Map.of("question", "q"));
        recorder.recordEnd("searchKnowledgeBase", start, "success", null, "citations=c1");

        List<ToolCallRecord> records = recorder.getAndClearRecords();
        assertEquals(1, records.size());
        assertEquals("citations=c1", records.get(0).getOutputSummary());
    }

    @Test
    void captureToolContext_aggregatesOutputSummaries() {
        MDC.put("traceId", "trace-1");
        long start = recorder.recordStart("searchKnowledgeBase", Map.of("question", "q"));
        recorder.recordEnd("searchKnowledgeBase", start, "success", null, "citations=chunk1,chunk2");

        String ctx = recorder.captureToolContext();
        assertEquals("searchKnowledgeBase:citations=chunk1,chunk2", ctx);

        recorder.getAndClearRecords();
        assertEquals("", recorder.captureToolContext());
    }

    @Test
    void clearRecords_clearsThreadLocalRecords() {
        MDC.put("traceId", "trace-1");
        long start = recorder.recordStart("searchKnowledgeBase", Map.of("question", "q"));
        recorder.recordEnd("searchKnowledgeBase", start, "success", null, "citations=c1");

        recorder.clearRecords();

        assertEquals("", recorder.captureToolContext());
    }
}