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

    /** 租户工作流定义管理页面（DSL 表单 CRUD + 启停） */
    @GetMapping("/workflow-definitions")
    public String workflowDefinitions() {
        return "workflow-definitions";
    }

    @GetMapping("/audit-log.html")
    public String auditLog() {
        return "audit-log";
    }
}
