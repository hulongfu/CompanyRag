package com.company.rag.web;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审批中心可见性回归锁（spec §6.1）。
 *
 * <p>存在理由：分组门禁与待办过滤全部通过后，业务 user 仍可能「看不到、点不到」——
 * 历史上 doc/flow 两个 Tab 由 {@code canApproveDoc = isAdmin || role === 'manager'} 守卫，
 * 而系统 role 取值域只有 admin/user/viewer，该判断实际恒等于 isAdmin。
 * Service 层测的是「直接调 API 能批」，测不出「用户看得到」，故必须用静态断言锁死。</p>
 *
 * <p>口径与 {@code WorkflowDdlTest} / {@code VendorAssetsTest} 一致：从 classpath 读资源做字符串守卫，
 * 不拉 Spring 上下文。</p>
 */
class ApprovalCenterUiGuardTest {

    private static String template() throws Exception {
        try (InputStream in = new ClassPathResource("templates/approval-center.html").getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void approvalTabs_areNotGuardedByCanApproveDoc() throws Exception {
        String html = template();
        for (String paneName : List.of("doc", "flow")) {
            String marker = "<el-tab-pane name=\"" + paneName + "\"";
            int at = html.indexOf(marker);
            assertThat(at).as("找不到 %s Tab 的 el-tab-pane，页面结构变了需同步本守卫", paneName).isGreaterThan(-1);
            String line = html.substring(at, html.indexOf('\n', at));
            assertThat(line).as("%s Tab 的 v-if 不得再引用 canApproveDoc", paneName)
                    .doesNotContain("canApproveDoc");
        }
    }

    @Test
    void managerRoleLiteral_isGone() throws Exception {
        // 全系统没有任何用户 role 为 manager（角色取值域见 sql/init.sql），
        // 该判断永不成立，留着就会让普通业务 user 永远看不到审批 Tab
        assertThat(template()).doesNotContain("role === 'manager'");
    }

    @Test
    void nonViewerVisibilityIsTheReplacement() throws Exception {
        // 替换判据必须存在：viewer 本就进不了审批接口，保留其不可见可少一次必然 403 的请求
        assertThat(template()).contains("canEnterApproval");
    }
}