-- V10: 加固 current_tenant_id()，空串 GUC 不再抛异常
--
-- 背景：
--   RESET app.tenant_id 或 SET LOCAL app.tenant_id = <id> 事务结束后，GUC 值变为空串 ''
--   （实测 current_setting('app.tenant_id', true) 返回 ''，不是 NULL）。
--   旧函数 COALESCE(current_setting('app.tenant_id', true)::BIGINT, 0) 中 ''::BIGINT
--   抛 "invalid input syntax for type bigint: \"\""，导致所有依赖 RLS 的查询 500。
--
-- 修复：
--   NULLIF('', '') -> NULL -> COALESCE(NULL, 0) -> 0，
--   RLS 按 tenant_id = 0 静默过滤（fail-closed：看不到任何租户行，但不报错）。
--
-- 执行身份：DBA / superuser（CREATE OR REPLACE FUNCTION 需要函数属主 postgres）
-- 作用范围：public schema 单个函数，不涉及租户表
-- 幂等性：CREATE OR REPLACE 可重复执行
-- 验证：
--   SET app.tenant_id = '';
--   SELECT current_tenant_id();  -- 期望 0，不报错
--   RESET app.tenant_id;

CREATE OR REPLACE FUNCTION public.current_tenant_id() RETURNS BIGINT AS $$
BEGIN
    RETURN COALESCE(NULLIF(current_setting('app.tenant_id', true), '')::BIGINT, 0);
END;
$$ LANGUAGE plpgsql STABLE;

COMMENT ON FUNCTION public.current_tenant_id() IS
    '租户上下文读取：空串/未设置均折为 0（fail-closed，避免 RLS 查询因类型转换异常 500）';
