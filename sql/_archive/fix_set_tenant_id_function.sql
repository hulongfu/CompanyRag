-- ================================================
-- ⚠️ 已归档，禁止执行 —— 见 sql/_archive/README.md
-- ================================================
-- 修复 set_tenant_id 函数：从 SET LOCAL 改为 SET
-- ================================================
-- 问题：TenantInterceptor 在事务外调用 setTenantContext，
--       SET LOCAL 只在事务内生效，导致 RLS 失败
-- 解决：使用 SET 在整个 session 生效
--
-- 归档原因：全仓已无 Java 代码调用 set_tenant_id()，
--   TenantSchemaInterceptor 直接执行 SET app.tenant_id，
--   本脚本对全新环境无意义；存量库早已修复完成。
-- ================================================

-- 修改 set_tenant_id 函数，使用 SET 而不是 SET LOCAL
CREATE OR REPLACE FUNCTION set_tenant_id(p_tenant_id BIGINT) RETURNS VOID AS $$
BEGIN
    EXECUTE format('SET app.tenant_id = %L', p_tenant_id);
END;
$$ LANGUAGE plpgsql;

-- 验证函数已修改
-- SELECT prosrc FROM pg_proc WHERE proname = 'set_tenant_id';