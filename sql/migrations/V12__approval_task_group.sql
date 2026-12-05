-- ================================================
-- 审批任务表增加分组归属（approver_group_id）- 数据库迁移 V12
-- 目的：
--   1. workflow_approval_task 增加 approver_group_id 列
--   2. approver_role 放开 NOT NULL（分组任务的 role 为 NULL）
--   3. 增加 chk_wf_appr_target：二者恰居其一
-- 日期：2026-12-03
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径：新建租户由 WorkflowDdl.TEMPLATE 的 CREATE 段直接建出新结构；
--   存量租户由 SchemaMigrationConfig.migrateWorkflowTables 重放 TEMPLATE 的 ALTER 段补齐。
--   生产以非属主启动时同上，需 DBA 以 superuser 手工执行（spec §8 P5）。
--
-- 列定义 / 约束名 / CHECK 表达式单一来源：
--   WorkflowDdl.APPROVER_GROUP_ID_COLUMN / APPROVER_TARGET_CONSTRAINT / APPROVER_TARGET_CHECK
--   （由 WorkflowDdlTest.v12MigrationAndInitSqlReuseTheSharedColumnAndConstraintLiterals 守卫）。
--   三处字面量必须逐字一致：DROP CONSTRAINT 只认同名约束，名字漂移会在同一张表叠出两条 CHECK。
--
-- 对存量数据成立：所有历史行 approver_role 非空、approver_group_id 为新列默认 NULL，
--   包括 approver_role='manager' 那批（spec §1.3 已知不一致，本次不修）。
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
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task ADD COLUMN IF NOT EXISTS approver_group_id BIGINT NULL', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task ALTER COLUMN approver_role DROP NOT NULL', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task DROP CONSTRAINT IF EXISTS chk_wf_appr_target', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task ADD CONSTRAINT chk_wf_appr_target CHECK ((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1)', schema_record.schema_name);
    END LOOP;
END $$;