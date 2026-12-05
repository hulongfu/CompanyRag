-- ================================================
-- CompanyRag 数据库初始化脚本
-- ================================================
-- 设计原则：
-- 1. public schema 只存放系统级表（租户、用户）
-- 2. 每个租户的业务表（文档、chunk、向量、会话）独立存放在 tenant_{code} schema
-- 3. 通过 Schema 实现物理数据隔离
-- ================================================

-- 创建扩展
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- ========== 创建应用专用用户（最小权限原则） ==========
-- 注意：该用户用于应用连接数据库，非超级用户，仅拥有被授权的 schema 权限
-- 与 RLS 策略配合实现深度防御（即使应用层 bug，数据库层仍有最后防线）
DO $$
BEGIN
    -- 如果用户不存在则创建
    IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'company_rag_app') THEN
        -- 口令由 00-init.sh 白名单 envsubst 渲染 ${RAG_DB_PASSWORD}（设计 §4.6），禁止硬编码
        CREATE USER company_rag_app WITH PASSWORD '${RAG_DB_PASSWORD}';
    END IF;
END
$$;

-- ========== 系统表（public Schema） ==========

-- 租户表
CREATE TABLE IF NOT EXISTS public.sys_tenant (
    id BIGSERIAL PRIMARY KEY,
    tenant_code VARCHAR(64) NOT NULL UNIQUE,
    tenant_name VARCHAR(128) NOT NULL,
    schema_name VARCHAR(64),             -- 独立 Schema 名称
    status INTEGER DEFAULT 1,            -- 0-禁用 1-启用
    contact_name VARCHAR(64),
    contact_phone VARCHAR(20),
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 用户表
CREATE TABLE IF NOT EXISTS public.sys_user (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES public.sys_tenant(id),
    username VARCHAR(64) NOT NULL,
    password VARCHAR(256) NOT NULL,
    display_name VARCHAR(128),
    email VARCHAR(128),
    role VARCHAR(32) DEFAULT 'user',     -- admin / user / viewer
    status INTEGER DEFAULT 1,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(tenant_id, username)
);

-- 审计日志表（平台级，tenant_id NOT NULL，登录取 SecurityUser 首个租户）
-- 存放所有租户的审计记录，显式存储于 public schema，须在 ignoreTable 中豁免
CREATE TABLE IF NOT EXISTS public.audit_log (
    id          BIGSERIAL PRIMARY KEY,
    -- 归属租户（审计回答"对哪个租户"）；登录时取 SecurityUser 首个租户，非空
    tenant_id   VARCHAR(32)  NOT NULL,
    -- 操作者
    user_id     BIGINT       NOT NULL,
    -- LOGIN / DELETE_DOCUMENT / EXECUTE_TOOL / DATABASE_QUERY / DOWNLOAD / MCP_TOOL 等
    action_type VARCHAR(32)  NOT NULL,
    target_type VARCHAR(32),
    target_id   VARCHAR(64),
    detail      TEXT,
    ip_address  VARCHAR(45),
    created_at  TIMESTAMP    NOT NULL DEFAULT now()
);
-- 查询索引（匹配 admin 按租户+操作类型+时间过滤）
CREATE INDEX IF NOT EXISTS idx_audit_log_tenant_action_time ON public.audit_log (tenant_id, action_type, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_audit_log_created ON public.audit_log (created_at DESC);
GRANT SELECT, INSERT, UPDATE, DELETE ON public.audit_log TO company_rag_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO company_rag_app;

-- ========== 业务表模板（用于动态创建租户 Schema） ==========
-- 以下 SQL 通过 TenantServiceImpl.createTenantSchema() 动态执行
-- 每个租户独立 Schema 中会创建这些表

/* 业务表模板开始

-- 文档表
CREATE TABLE rag_document (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    file_name VARCHAR(256) NOT NULL,
    file_type VARCHAR(32),
    file_size BIGINT,
    file_path VARCHAR(512),
    title VARCHAR(256),
    chunk_count INTEGER DEFAULT 0,
    status INTEGER DEFAULT 0,            -- -1 失败 0 待处理 1 已切分 2 已向量化
    publish_status VARCHAR(32) NOT NULL DEFAULT 'NONE',  -- 发布审批状态 NONE/PENDING_APPROVAL/PUBLISHING/PUBLISHED/REJECTED/EXPIRED
    error_msg TEXT,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 文档切分块表
CREATE TABLE doc_chunk (
    id BIGSERIAL PRIMARY KEY,
    document_id BIGINT NOT NULL REFERENCES rag_document(id) ON DELETE CASCADE,
    tenant_id BIGINT NOT NULL,
    chunk_index INTEGER NOT NULL,
    content TEXT NOT NULL,
    token_count INTEGER DEFAULT 0,
    split_strategy VARCHAR(32),
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 向量存储表（PGVector）
-- 注意：该表仅依赖 Schema 隔离，不使用 RLS
-- 原因：PgVectorStore 通过 TenantAwareJdbcTemplate 直连 JDBC，
-- 不经过 MyBatis 拦截器设置 app.tenant_id，
-- 强加 RLS 会导致 current_tenant_id()=0，所有向量 tenant_id=0，
-- 造成跨租户数据泄露 + 旧数据不可见
CREATE TABLE vector_store (
    id UUID PRIMARY KEY,
    content TEXT,
    metadata JSONB,
    embedding vector(1024)
);
CREATE INDEX idx_vector_store_embedding ON vector_store
    USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

-- 会话历史表
CREATE TABLE rag_session (
    id BIGSERIAL PRIMARY KEY,
    session_id VARCHAR(128) NOT NULL,
    tenant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    query TEXT NOT NULL,
    answer TEXT,
    context TEXT,
    tokens_input INTEGER DEFAULT 0,
    tokens_output INTEGER DEFAULT 0,
    latency_ms INTEGER DEFAULT 0,
    feedback SMALLINT DEFAULT 0,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 索引
CREATE INDEX idx_doc_tenant ON rag_document(tenant_id);
CREATE INDEX idx_chunk_document ON doc_chunk(document_id);
CREATE INDEX idx_chunk_document_tenant ON doc_chunk(tenant_id, document_id);
CREATE INDEX idx_session_tenant ON rag_session(tenant_id, session_id);
CREATE INDEX idx_session_feedback ON rag_session(tenant_id, feedback);
CREATE INDEX idx_chunk_content_trgm ON doc_chunk USING gin (content gin_trgm_ops);
CREATE INDEX idx_document_title_trgm ON rag_document USING gin (title gin_trgm_ops);

-- 通用审批工作流表（发布审批依赖）
-- 单一 DDL 源：company-rag-common 模块 constant.WorkflowDdl
-- 新建租户由 TenantServiceImpl.buildWorkflowTableSql 渲染，存量租户由
-- SchemaMigrationConfig.migrateWorkflowTables 启动兜底，此处仅为结构存档
CREATE TABLE workflow_instance (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    graph_id VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    current_node VARCHAR(128),
    interrupted_at VARCHAR(128),
    thread_id VARCHAR(256) NOT NULL,
    created_by VARCHAR(64),
    created_at TIMESTAMP DEFAULT now(),
    updated_at TIMESTAMP DEFAULT now()
);

CREATE TABLE workflow_approval_task (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    instance_id BIGINT NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    approver_role VARCHAR(64) NULL,
    approver_group_id BIGINT NULL,
    status VARCHAR(32) NOT NULL,
    payload_json TEXT,
    decision_reason VARCHAR(512) NULL,
    document_id BIGINT NULL,
    decided_at TIMESTAMP,
    created_at TIMESTAMP DEFAULT now(),
    CONSTRAINT chk_wf_appr_target CHECK ((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1)
);

CREATE INDEX idx_wf_inst_status ON workflow_instance (tenant_id, status);
CREATE INDEX idx_wf_task_tenant_status ON workflow_approval_task (tenant_id, status);
CREATE INDEX idx_wf_task_instance ON workflow_approval_task (instance_id);
-- 并发去重的唯一可靠防线：同一文档只允许一张待审批单（全仓无 RLock，「查后插」必然有竞态）
CREATE UNIQUE INDEX idx_wf_task_pending_doc ON workflow_approval_task (document_id)
    WHERE status = 'PENDING' AND document_id IS NOT NULL;

-- 审批目标列与约束的存量补丁（与 WorkflowDdl.TEMPLATE 尾部逐字一致，仅去 schema 前缀）
ALTER TABLE workflow_approval_task ADD COLUMN IF NOT EXISTS approver_group_id BIGINT NULL;
ALTER TABLE workflow_approval_task ALTER COLUMN approver_role DROP NOT NULL;
ALTER TABLE workflow_approval_task DROP CONSTRAINT IF EXISTS chk_wf_appr_target;
ALTER TABLE workflow_approval_task ADD CONSTRAINT chk_wf_appr_target CHECK ((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1);

ALTER TABLE workflow_instance ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow_instance FORCE ROW LEVEL SECURITY;
ALTER TABLE workflow_approval_task ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow_approval_task FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation_wf_instance ON workflow_instance;
CREATE POLICY tenant_isolation_wf_instance ON workflow_instance
    FOR ALL
    TO company_rag_app
    USING (tenant_id = current_tenant_id())
    WITH CHECK (tenant_id = current_tenant_id());
DROP POLICY IF EXISTS tenant_isolation_wf_task ON workflow_approval_task;
CREATE POLICY tenant_isolation_wf_task ON workflow_approval_task
    FOR ALL
    TO company_rag_app
    USING (tenant_id = current_tenant_id())
    WITH CHECK (tenant_id = current_tenant_id());

-- Agent 可选工作流：租户自建流程定义（结构单一来源：WorkflowDdl.TEMPLATE，逐字段一致）
CREATE TABLE IF NOT EXISTS workflow_definition (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    graph_id VARCHAR(128) NOT NULL,
    name VARCHAR(255) NOT NULL,
    description VARCHAR(1000),
    input_schema TEXT,
    spec_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    created_at TIMESTAMP DEFAULT now(),
    updated_at TIMESTAMP DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_wf_def_graph_id ON workflow_definition (graph_id);
ALTER TABLE workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128);
ALTER TABLE workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT;
ALTER TABLE workflow_instance ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128);
CREATE UNIQUE INDEX IF NOT EXISTS idx_wf_inst_idempotency ON workflow_instance (idempotency_key) WHERE idempotency_key IS NOT NULL;
ALTER TABLE workflow_definition ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow_definition FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation_wf_definition ON workflow_definition;
CREATE POLICY tenant_isolation_wf_definition ON workflow_definition
    FOR ALL TO company_rag_app
    USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
GRANT SELECT, INSERT, UPDATE, DELETE ON workflow_definition TO company_rag_app;
GRANT USAGE, SELECT ON SEQUENCE workflow_definition_id_seq TO company_rag_app;

-- 审批分组两表（单一 DDL 源：constant.ApproverGroupDdl，逐字段一致）
CREATE TABLE IF NOT EXISTS approver_group (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    created_at TIMESTAMP DEFAULT now(),
    updated_at TIMESTAMP DEFAULT now()
);
CREATE TABLE IF NOT EXISTS approver_group_member (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    group_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    created_at TIMESTAMP DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_approver_group_name ON approver_group (name);
CREATE INDEX IF NOT EXISTS idx_approver_group_mem_gid ON approver_group_member (group_id);
CREATE INDEX IF NOT EXISTS idx_approver_group_mem_uid ON approver_group_member (user_id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_approver_group_mem_uniq ON approver_group_member (group_id, user_id);
ALTER TABLE approver_group ENABLE ROW LEVEL SECURITY;
ALTER TABLE approver_group FORCE ROW LEVEL SECURITY;
ALTER TABLE approver_group_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE approver_group_member FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation_approver_group ON approver_group;
CREATE POLICY tenant_isolation_approver_group ON approver_group
    FOR ALL TO company_rag_app
    USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
DROP POLICY IF EXISTS tenant_isolation_approver_group_member ON approver_group_member;
CREATE POLICY tenant_isolation_approver_group_member ON approver_group_member
    FOR ALL TO company_rag_app
    USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
GRANT SELECT, INSERT, UPDATE, DELETE ON approver_group TO company_rag_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON approver_group_member TO company_rag_app;
GRANT USAGE, SELECT ON SEQUENCE approver_group_id_seq TO company_rag_app;
GRANT USAGE, SELECT ON SEQUENCE approver_group_member_id_seq TO company_rag_app;

-- 行级安全策略（移除 postgres 后门，增加 WITH CHECK + FORCE RLS）
-- 注意：vector_store 表不使用 RLS，仅通过 Schema 隔离
ALTER TABLE rag_document ENABLE ROW LEVEL SECURITY;
ALTER TABLE rag_document FORCE ROW LEVEL SECURITY;
ALTER TABLE doc_chunk ENABLE ROW LEVEL SECURITY;
ALTER TABLE doc_chunk FORCE ROW LEVEL SECURITY;
ALTER TABLE rag_session ENABLE ROW LEVEL SECURITY;
ALTER TABLE rag_session FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS tenant_isolation_document ON rag_document;
CREATE POLICY tenant_isolation_document ON rag_document
    FOR ALL
    TO company_rag_app
    USING (tenant_id = current_tenant_id())
    WITH CHECK (tenant_id = current_tenant_id());
DROP POLICY IF EXISTS tenant_isolation_chunk ON doc_chunk;
CREATE POLICY tenant_isolation_chunk ON doc_chunk
    FOR ALL
    TO company_rag_app
    USING (tenant_id = current_tenant_id())
    WITH CHECK (tenant_id = current_tenant_id());
DROP POLICY IF EXISTS tenant_isolation_session ON rag_session;
CREATE POLICY tenant_isolation_session ON rag_session
    FOR ALL
    TO company_rag_app
    USING (tenant_id = current_tenant_id())
    WITH CHECK (tenant_id = current_tenant_id());

业务表模板结束 */

-- ========== 回答评估 / 回归快照表（仅注释存档，不在此执行） ==========
-- 本段为归档参考，实际 DDL 由代码驱动：
--  - rag_session.feedback 列 + idx_session_feedback 索引：
--      * 新建租户：TenantServiceImpl.buildCreateTableSql / buildCreateIndexSql
--      * 存量租户：SchemaMigrationConfig.migrateRagSessionFeedbackColumn（启动迁移 runner）
--  - eval_regression_report 表 + 索引 + RLS：
--      * 新建租户：TenantServiceImpl.createTenantSchema（EvalRegressionReportDdl.build）
--      * 存量租户：SchemaMigrationConfig.migrateEvalRegressionReportTable（启动迁移 runner）
--    单一 DDL 源：company-rag-common 模块 constant.EvalRegressionReportDdl

-- ========== 默认数据 ==========
INSERT INTO public.sys_tenant (tenant_code, tenant_name, status)
VALUES ('default', '默认租户', 1)
ON CONFLICT (tenant_code) DO NOTHING;

-- 不在此预设 schema_name：应用启动时 tenantSchemaInitializer 仅对 schema_name 为空的租户
-- 执行 createTenantSchema（建 schema + 业务表 + RLS + 回写 schema_name）。
-- 若此处提前写入 schema_name，初始化器会判定"已初始化"而跳过建表，
-- 导致全新库上 tenant_default schema 与业务表全部缺失（IT 与文档链路均不可用）。

-- 默认密码：admin123 (BCrypt 加密)
INSERT INTO public.sys_user (tenant_id, username, password, display_name, role)
VALUES (1, 'admin', '$2a$10$TOcenEkJxTYAwu6fFcnzDuULyUwDKl1nEbY601V9qRiqZ7o0EAbbO', '管理员', 'admin')
ON CONFLICT (tenant_id, username) DO UPDATE SET password = '$2a$10$TOcenEkJxTYAwu6fFcnzDuULyUwDKl1nEbY601V9qRiqZ7o0EAbbO';

-- ========== 用户-租户关联表（登录链路必需） ==========
-- AuthController 认证通过后需查 sys_user_tenant_rel 取用户关联租户；该表缺失会导致
-- 全新库登录报 "relation sys_user_tenant_rel does not exist" 并返回 401。
-- 表名/列与 company-rag-tenant/src/main/resources/sql/user_tenant_rel_ddl.sql 一致；
-- 此处保留 sys_user.tenant_id 历史列（audit_log 等仍在用），仅补关联表。
CREATE TABLE IF NOT EXISTS public.sys_user_tenant_rel (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES public.sys_user(id),
    tenant_id BIGINT NOT NULL REFERENCES public.sys_tenant(id),
    UNIQUE (user_id, tenant_id)
);
CREATE INDEX IF NOT EXISTS idx_user_tenant_rel_user_id ON public.sys_user_tenant_rel(user_id);
CREATE INDEX IF NOT EXISTS idx_user_tenant_rel_tenant_id ON public.sys_user_tenant_rel(tenant_id);

-- ========== 授予 company_rag_app 对 public schema 系统表的权限 ==========
-- 注意：这些授权必须在 RLS 策略之前，否则公司应用无法访问系统表
-- sys_tenant 需写权限：启动初始化器 createTenantSchema 回写 schema_name（updateById），
-- 且 admin 通过 TenantController 支持租户增删改。仅 SELECT 会导致回写报
-- "permission denied for table sys_tenant"，租户 schema 初始化整体失败。
GRANT SELECT, INSERT, UPDATE, DELETE ON public.sys_tenant TO company_rag_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.sys_user TO company_rag_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.sys_user_tenant_rel TO company_rag_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO company_rag_app;
-- 库级 CREATE：应用启动时 TenantServiceImpl.createTenantSchema 需 CREATE SCHEMA tenant_{code}。
-- 最小权限用户 company_rag_app 若无该权限，全新库上租户 schema/业务表全部建不起来
-- （历史 dev 用超管连库掩盖了此缺口）。范围仅限本库，不授予任何 SUPERUSER/角色权限。
GRANT CREATE, CONNECT ON DATABASE company_rag TO company_rag_app;

-- admin 关联默认租户（登录时取首个关联租户作为当前租户）
INSERT INTO public.sys_user_tenant_rel (user_id, tenant_id)
SELECT u.id, t.id
FROM public.sys_user u, public.sys_tenant t
WHERE u.username = 'admin' AND t.tenant_code = 'default'
  AND NOT EXISTS (
      SELECT 1 FROM public.sys_user_tenant_rel rel
      WHERE rel.user_id = u.id AND rel.tenant_id = t.id
  );

-- ========== RLS 辅助函数（用于所有 Schema） ==========
CREATE OR REPLACE FUNCTION set_tenant_id(p_tenant_id BIGINT) RETURNS VOID AS $$
BEGIN
    -- 用会话级 SET 而非 SET LOCAL：本函数在事务外也会被调用（历史归档 fix_set_tenant_id_function.sql 有据），
    -- SET LOCAL 只在事务块内生效，事务外调用后 current_tenant_id() 读不到值，RLS 静默过滤为空。
    -- 常规路径 TenantSchemaInterceptor 直接执行 SET app.tenant_id，本函数仅为外部/手工调用兜底。
    EXECUTE format('SET app.tenant_id = %L', p_tenant_id);
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION current_tenant_id() RETURNS BIGINT AS $$
BEGIN
    -- RESET app.tenant_id / SET LOCAL 事务结束后 GUC 是空串 '' 而非 NULL，
    -- 直接 ::BIGINT 会抛 "invalid input syntax for type bigint"，导致所有 RLS 查询 500。
    -- NULLIF 把空串折成 NULL，再 COALESCE 落到 0（fail-closed：看不到任何租户行，但不报错）。
    RETURN COALESCE(NULLIF(current_setting('app.tenant_id', true), '')::BIGINT, 0);
END;
$$ LANGUAGE plpgsql STABLE;
