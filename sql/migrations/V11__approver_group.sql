-- ================================================
-- 审批分组（approver_group / approver_group_member）- 数据库迁移 V11
-- 目的：
--   为每个租户 schema 创建审批分组两表（含 4 个索引 + RLS + policy + GRANT），
--   使业务人员能用「财务组」这类业务名配置审批人，而不是只能填 admin/user/viewer。
-- 日期：2026-12-03
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径有两条：① 新建租户 TenantServiceImpl.createTenantSchema；
--   ② 存量租户启动 runner SchemaMigrationConfig.migrateApproverGroupTables。
--   但 production 以非属主 company_rag_app 启动时，DDL 会因 must be owner 被降级为 warn，
--   结构不会落地 —— 因此【生产环境必须由 DBA 以 superuser 手动执行本文件与 V12】，
--   否则分组接口会报 relation does not exist（spec §8 P5）。
--
-- 结构单一来源：company-rag-common 模块 constant.ApproverGroupDdl
--   （由 ApproverGroupDdlTest.v11MigrationCoversSameColumnsIndexesPoliciesAndGrants 机器守卫）。
-- CREATE ... IF NOT EXISTS / DROP POLICY IF EXISTS 保证重复执行幂等。
-- ================================================

DO $$
DECLARE
    schema_record RECORD;
BEGIN
    FOR schema_record IN
        SELECT schema_name
        FROM information_schema.schemata
        WHERE schema_name LIKE 'tenant_%'
    LOOP
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.approver_group (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                name VARCHAR(64) NOT NULL,
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            )', schema_record.schema_name);
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.approver_group_member (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                group_id BIGINT NOT NULL,
                user_id BIGINT NOT NULL,
                created_at TIMESTAMP DEFAULT now()
            )', schema_record.schema_name);
        EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_name ON %1$I.approver_group (name)', schema_record.schema_name);
        EXECUTE format('CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_gid ON %1$I.approver_group_member (group_id)', schema_record.schema_name);
        EXECUTE format('CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uid ON %1$I.approver_group_member (user_id)', schema_record.schema_name);
        EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uniq ON %1$I.approver_group_member (group_id, user_id)', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group_member ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group_member FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_approver_group ON %1$I.approver_group', schema_record.schema_name);
        EXECUTE format('CREATE POLICY tenant_isolation_approver_group ON %1$I.approver_group FOR ALL TO company_rag_app USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())', schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_approver_group_member ON %1$I.approver_group_member', schema_record.schema_name);
        EXECUTE format('CREATE POLICY tenant_isolation_approver_group_member ON %1$I.approver_group_member FOR ALL TO company_rag_app USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())', schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.approver_group TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.approver_group_member TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.approver_group_id_seq TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.approver_group_member_id_seq TO company_rag_app', schema_record.schema_name);
    END LOOP;
END $$;