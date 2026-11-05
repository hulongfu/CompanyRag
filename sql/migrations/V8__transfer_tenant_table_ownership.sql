-- ================================================
-- 租户业务表属主转移至应用账号 - 数据库迁移 V8
-- 目的：
--   把每个 tenant_* schema 内业务表的属主从 postgres 转给 company_rag_app，
--   使应用启动 runner（SchemaMigrationConfig）中的 DDL 能真正落地。
-- 日期：2026-11-05
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   必须由 DBA 以 superuser（postgres）手动执行一次。
--   执行时机：应用首启建完租户 schema 之后（表不存在时脚本是 no-op）。
--   执行完重启应用即可看到 SchemaMigrationConfig 不再输出「跳过 DDL」告警。
--
-- 背景：
--   SchemaMigrationConfig 的 8 个 runner 会逐 schema 执行「建表 + 建索引 + 启用 RLS + 建 policy + GRANT」。
--   其中 CREATE TABLE IF NOT EXISTS 对已存在的表只返回 NOTICE，不报错；
--   但紧随其后的 CREATE INDEX / ALTER TABLE ... ENABLE ROW LEVEL SECURITY 要求【表属主】权限，
--   而存量表属主是 postgres、应用账号只有 schema 级 CREATE 权限，于是整批 DDL 失败，
--   被兜底为 WARN「无表属主权限，结构已由迁移/部署方建好」——新增列/索引/RLS 策略因此永远不会自动生效。
--
-- 为什么可以安全转移：
--   1. 所有租户表的 RLS 均为 ENABLE + FORCE（relforcerowsecurity = true），
--      FORCE 语义即「连表属主也受策略约束」，转属主不会削弱行级隔离。
--      实测：转属主后以 company_rag_app 查询未设 app.tenant_id → 0 行；设 app.tenant_id=1 → 正常返回。
--   2. ALTER TABLE ... OWNER TO 会级联转移该表的索引与 owned sequence（BIGSERIAL 的 _id_seq），
--      无需单独处理；实测 tenant_* 下的序列全部是 owned sequence，不存在孤立序列。
--   3. 应用账号 company_rag_app 仍非 superuser、无 bypassrls，权限模型不变。
--
-- 幂等性：
--   仅对「当前属主不是 company_rag_app」的表执行，重复执行无副作用。
-- ================================================

DO $$
DECLARE
    table_record RECORD;
    transferred_count INT := 0;
BEGIN
    -- 遍历所有 tenant_* schema 下的普通表（relkind='r'），按当前属主过滤
    FOR table_record IN
        SELECT n.nspname AS schema_name, c.relname AS table_name
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname LIKE 'tenant\_%'          -- 转义下划线，避免匹配到 tenantX 之类
          AND c.relkind = 'r'
          AND pg_get_userbyid(c.relowner) <> 'company_rag_app'
        ORDER BY n.nspname, c.relname
    LOOP
        EXECUTE format('ALTER TABLE %I.%I OWNER TO company_rag_app',
                       table_record.schema_name, table_record.table_name);
        transferred_count := transferred_count + 1;
        RAISE NOTICE '属主已转移：%.% -> company_rag_app',
                     table_record.schema_name, table_record.table_name;
    END LOOP;

    RAISE NOTICE 'V8 完成：共转移 % 张表的属主', transferred_count;
END $$;

-- ========== 校验：应当返回 0 行 ==========
-- SELECT n.nspname, c.relname, pg_get_userbyid(c.relowner) AS owner
-- FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
-- WHERE n.nspname LIKE 'tenant\_%' AND c.relkind = 'r'
--   AND pg_get_userbyid(c.relowner) <> 'company_rag_app';

-- ========== 校验：RLS 仍为 ENABLE + FORCE（vector_store / graph* 除外，它们只靠 schema 隔离） ==========
-- SELECT n.nspname, c.relname, c.relrowsecurity, c.relforcerowsecurity
-- FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
-- WHERE n.nspname LIKE 'tenant\_%' AND c.relkind = 'r'
-- ORDER BY 1, 2;