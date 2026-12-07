package com.company.rag.web.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 前端页面路由 - 前后端一体化
 */
@Controller
public class PageController {

    @GetMapping({"/", "/index", "/chat"})
    public String index() {
        return "index";
    }

    @GetMapping("/login")
    public String login() {
        return "login";
    }

    @GetMapping("/documents")
    public String documents() {
        return "documents";
    }

    @GetMapping("/admin")
    public String admin() {
        return "admin";
    }

    /** 回答评估中心页面 */
    @GetMapping("/eval")
    public String eval() {
        return "eval";
    }

    /** 审批中心页面（工具审批 + 文档发布审批，两个 Tab） */
    @GetMapping("/approval-center")
    public String approvalCenter() {
        return "approval-center";
    }

    /** MCP 服务器状态管理页面 */
    @GetMapping("/mcp-status")
    public String mcpStatus() {
        return "mcp-status";
    }

    /**
     * 租户工作流定义管理页面（DSL 表单 CRUD + 启停）。
     *
     * <p><b>页面路由刻意不加方法级鉴权</b>：本项目的 access token 只由前端 fetch 放进
     * {@code Authorization} header，而 {@code window.location.href} 的顶级导航带不出该 header；
     * 若在此声明 {@code @PreAuthorize("hasRole('ADMIN')")}，连管理员点入口都会收到 403 JSON
     * （Security 链 permitAll 放行后，方法级拦截抛 AccessDeniedException → GlobalExceptionHandler）。</p>
     *
     * <p>管理员门禁分两层：① workflow-definitions.html 挂载时按 localStorage.role 拦截并跳回首页；
     * ② 真正的写 API 在 WorkflowDefinitionController 逐端点 {@code hasRole('ADMIN')}，
     * 读 API 对非 ADMIN 裁剪 specJson/inputSchema。页面骨架本身不含可编辑定义的数据。</p>
     */
    @GetMapping("/workflow-definitions")
    public String workflowDefinitions() {
        return "workflow-definitions";
    }

    @GetMapping("/audit-log.html")
    public String auditLog() {
        return "audit-log";
    }
}
