-- ================================================
-- 文档发布审批（接入通用工作流底座）- 数据库迁移 V5
-- 目的：为 rag_document 增加 publish_status 列，承载发布审批状态机
-- 日期：2026-10-19
-- ================================================
--
-- 说明：
-- 1. 本脚本为【手动执行】（Flyway 已禁用），放入 sql/migrations/。
-- 2. publish_status 与既有 status（ETL 处理进度 -1/0/1/2）语义完全解耦：
--    status 描述「解析/切分/向量化」进度，publish_status 描述「是否对检索可见」。
-- 3. 状态取值（六态，与 DocumentPublishService 常量、sql/init.sql 注释一一对应）：
--    NONE（未进入发布流程）/ PENDING_APPROVAL（待审批，尚未向量化）/
--    PUBLISHING（生效中，审批通过后置段向量化中）/ PUBLISHED（已上架）/
--    REJECTED（已拒绝）/ EXPIRED（审批超时，由对账 Job 联动写入）。
--    唯一权威源是本列，唯一写入口是 DocumentPublishService；Document.publishStatus
--    标了 @TableField(updateStrategy = NEVER)，实体更新一律忽略该列。
-- 4. 列作用于【每个租户 schema】，故使用 DO 循环动态 DDL，与 V1/V3/V4 风格一致；
--    ADD COLUMN IF NOT EXISTS 保证重复执行幂等。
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
            ALTER TABLE %1$I.rag_document
                ADD COLUMN IF NOT EXISTS publish_status VARCHAR(32) NOT NULL DEFAULT ''NONE''
        ', schema_record.schema_name);
    END LOOP;
END $$;

-- ================================================
-- 验证脚本（手动执行）
-- ================================================
-- 1. 确认每个租户 schema 的 rag_document 已有 publish_status 列
--    SELECT table_schema, column_name, data_type, column_default
--    FROM information_schema.columns
--    WHERE table_name = 'rag_document' AND column_name = 'publish_status' ORDER BY 1;
--
-- 2. 确认存量行回填为默认值 NONE
--    SELECT count(*) FROM tenant_xxx.rag_document WHERE publish_status IS DISTINCT FROM 'NONE';
-- ================================================
