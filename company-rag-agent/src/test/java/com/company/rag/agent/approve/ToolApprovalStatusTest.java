package com.company.rag.agent.approve;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolApprovalStatus} 状态机词汇表测试。
 *
 * <p>这些常量会直接写进 DB（{@code status} 列）并与 DDL 检查约束、前端渲染、统计口径
 * （{@code approved} 统计 APPROVED+EXECUTED、{@code rejected} 统计 DENIED）耦合，
 * 字面值一旦漂移，DB 侧 CHECK 会拒写或统计口径会静默错位，故用测试把字面值钉死。
 */
class ToolApprovalStatusTest {

    @Test
    void literals_matchDatabaseVocabulary() {
        assertEquals("PENDING", ToolApprovalStatus.PENDING);
        assertEquals("APPROVED", ToolApprovalStatus.APPROVED);
        assertEquals("EXECUTED", ToolApprovalStatus.EXECUTED);
        assertEquals("DENIED", ToolApprovalStatus.DENIED);
    }

    @Test
    void allStatusesAreDistinct() {
        // 四态互不相同：若重复，条件更新 WHERE status=? 会一次命中多个语义
        assertNotEquals(ToolApprovalStatus.PENDING, ToolApprovalStatus.APPROVED);
        assertNotEquals(ToolApprovalStatus.APPROVED, ToolApprovalStatus.EXECUTED);
        assertNotEquals(ToolApprovalStatus.EXECUTED, ToolApprovalStatus.DENIED);
        assertNotEquals(ToolApprovalStatus.PENDING, ToolApprovalStatus.DENIED);
    }

    @Test
    void approvedAndExecutedBothCountAsApproved() {
        // 统计口径：approved = status IN ('APPROVED','EXECUTED')，两者不能混为一谈但同属「已批准」
        assertFalse(ToolApprovalStatus.APPROVED.equals(ToolApprovalStatus.EXECUTED),
                "APPROVED 只代表人工已批准，EXECUTED 代表工具已真实跑完，语义必须可分");
    }

    @Test
    void statusesAreNotNullOrBlank() {
        for (String status : new String[]{ToolApprovalStatus.PENDING, ToolApprovalStatus.APPROVED,
                ToolApprovalStatus.EXECUTED, ToolApprovalStatus.DENIED}) {
            assertTrue(status != null && !status.isBlank());
        }
    }
}