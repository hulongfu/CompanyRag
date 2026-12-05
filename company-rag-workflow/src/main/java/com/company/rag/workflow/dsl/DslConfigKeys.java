package com.company.rag.workflow.dsl;

/**
 * DSL 节点 config 的共享键名。
 *
 * <p>存在理由：同一键名有三个使用点 —— {@code GraphSpecValidator}（保存期校验）、
 * {@code JsonGraphCompiler}（编译期读取）、{@code ApproverGroupService}（删组反查 spec_json）。
 * 三处各写字面量时，改一处即静默失联（校验放行、编译读不到、反查漏报）。</p>
 *
 * <p>{@code web → workflow} 依赖合法（{@code check-module-deps.sh} 白名单），故 web 侧可直接引用。</p>
 */
public final class DslConfigKeys {

    private DslConfigKeys() {
    }

    /** interrupt 节点的审批角色（历史方式，取值域是权限角色 admin/user/viewer） */
    public static final String CONFIG_APPROVER_ROLE = "approverRole";

    /** interrupt 节点的审批分组 ID（推荐方式，存 id 不存名：改名不断链，spec §4.2） */
    public static final String CONFIG_APPROVER_GROUP = "approverGroup";

    /** 审批节点类型 */
    public static final String TYPE_INTERRUPT = "interrupt";
}