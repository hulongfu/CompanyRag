package com.company.rag.common.constant;

/**
 * 审批分组两张表的 DDL 单一来源（spec §3.1 / §3.4）。
 *
 * <p>存在理由与 {@link WorkflowDdl} 完全同款：两张表既要在<b>新建租户</b>时由
 * {@code TenantServiceImpl.createTenantSchema} 创建，也要在<b>存量租户</b>启动时由
 * bootstrap 的兜底 runner 补齐，DBA 手工通道（{@code sql/migrations/V11__approver_group.sql}）
 * 是第三份。两处各写一份必然漂移，故模板集中在此，调用方只渲染 schema。</p>
 *
 * <p>模板内占位全部为索引式 {@code %1$s} 且都等于同一 schemaName，切勿改成普通 {@code %s}
 * 多参展开（只会填第一个，其余残留导致 MissingFormatArgumentException）。</p>
 *
 * <p><b>自带 RLS 与 GRANT 是硬要求</b>：{@code createTenantSchema} 自己的 rlsSql/grantSql
 * 只覆盖 rag_document/doc_chunk/rag_session/rag_session_meta 四张表，不含任何工作流与分组表。
 * 漏写会得到「表建好但 company_rag_app 无权限」的半残租户。</p>
 */
public final class ApproverGroupDdl {

    private ApproverGroupDdl() {
        // 工具类，禁止实例化
    }

    private static final String TEMPLATE = """
            CREATE TABLE IF NOT EXISTS %1$s.approver_group (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                name VARCHAR(64) NOT NULL,
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            );
            CREATE TABLE IF NOT EXISTS %1$s.approver_group_member (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                group_id BIGINT NOT NULL,
                user_id BIGINT NOT NULL,
                created_at TIMESTAMP DEFAULT now()
            );
            -- name 唯一索引建在租户 schema 内 ⇒ 天然只在本租户唯一（两个租户都能有「财务组」）
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_name ON %1$s.approver_group (name);
            CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_gid ON %1$s.approver_group_member (group_id);
            CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uid ON %1$s.approver_group_member (user_id);
            -- 防同一用户重复入组（服务层亦校验，双保险）
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uniq ON %1$s.approver_group_member (group_id, user_id);
            ALTER TABLE %1$s.approver_group ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.approver_group FORCE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.approver_group_member ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.approver_group_member FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_approver_group ON %1$s.approver_group;
            CREATE POLICY tenant_isolation_approver_group ON %1$s.approver_group
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            DROP POLICY IF EXISTS tenant_isolation_approver_group_member ON %1$s.approver_group_member;
            CREATE POLICY tenant_isolation_approver_group_member ON %1$s.approver_group_member
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.approver_group TO company_rag_app;
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.approver_group_member TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.approver_group_id_seq TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.approver_group_member_id_seq TO company_rag_app;
            """;

    /**
     * 生成指定租户 schema 下审批分组两表的完整 DDL（建表 + 4 索引 + RLS + policy + GRANT）。
     *
     * @param schemaName 目标 schema（须已通过正则白名单校验后才可调用）
     * @return 可直接经 {@code jdbcTemplate.execute(...)} 执行的 DDL 文本
     */
    public static String build(String schemaName) {
        return String.format(TEMPLATE, schemaName);
    }
}