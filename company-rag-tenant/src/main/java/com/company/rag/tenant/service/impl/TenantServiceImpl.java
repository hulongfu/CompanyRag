package com.company.rag.tenant.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.rag.common.constant.ApproverGroupDdl;
import com.company.rag.common.constant.EvalRegressionReportDdl;
import com.company.rag.common.constant.WorkflowDdl;
import com.company.rag.common.exception.BizException;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import com.company.rag.tenant.model.Tenant;
import com.company.rag.tenant.model.User;
import com.company.rag.tenant.model.UserTenantRel;
import com.company.rag.tenant.service.TenantService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class TenantServiceImpl implements TenantService {

    private final TenantMapper tenantMapper;
    private final UserMapper userMapper;
    private final UserTenantRelMapper userTenantRelMapper;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogService auditLogService;

    @Override
    public Tenant getByCode(String tenantCode) {
        return tenantMapper.selectOne(
                new LambdaQueryWrapper<Tenant>().eq(Tenant::getTenantCode, tenantCode));
    }

    @Override
    public Tenant getById(Long id) {
        return tenantMapper.selectById(id);
    }

    /**
     * 归一化租户 schema 名：一律转小写。
     * <p>
     * PostgreSQL 对不带双引号的标识符（CREATE SCHEMA xxx）会折叠为小写，
     * 若直接沿用含大写的 tenantCode 拼接值，则「实际 schema 名」与「存 sys_tenant.schema_name 的值」
     * 会因大小写不一致而失配（如收敛器反查、search_path 设置均按 schema_name 精确匹配）。
     * 统一转小写可保证两者始终一致，避免此类脏数据隐患。
     */
    String normalizeSchemaName(String tenantCode) {
        return "tenant_" + tenantCode.toLowerCase();
    }

    @Override
    @Transactional
    public void createTenantSchema(Tenant tenant) {
        String schemaName = normalizeSchemaName(tenant.getTenantCode());
        // 校验schema名称合法性，防止SQL注入
        if (!schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
            throw new BizException("非法Schema名称: " + schemaName);
        }

        // 1. 创建独立Schema
        jdbcTemplate.execute("CREATE SCHEMA IF NOT EXISTS " + schemaName);

        // 2. 在Schema中创建业务表
        String createTableSql = buildCreateTableSql(schemaName);
        jdbcTemplate.execute(createTableSql);

        // 2.1 工作流基础设施表（company-rag-workflow 模块：实例表 + 审批任务表）
        //     与既有表一致启用 RLS 行级安全（深度防御），app.tenant_id 由 TenantSchemaInterceptor
        //     与 TenantAwareDataSource 在连接级设置，policy 据此隔离。
        jdbcTemplate.execute(buildWorkflowTableSql(schemaName));

        // 2.2 审批分组两表（spec §3.3 路径 A）：与 workflow 表同为「租户内业务表」，
        //     走租户 schema 才能吃到 RLS 且让分组名只在本租户唯一。
        //     缺表的后果是分组接口与分组审批单全报 relation does not exist。
        jdbcTemplate.execute(buildApproverGroupTableSql(schemaName));

        // 2.5 回归评估快照表（spec §3.2.3）：独立 DDL 源（common 模块 EvalRegressionReportDdl.build），
        //     以单参渲染 schema，避免与 buildCreateTableSql 的 23 个 %s 占位纠缠；
        //     建表 + 2 索引 + RLS + policy + grant 一并落地（回归功能依赖该表，缺表会静默零回归）。
        jdbcTemplate.execute(EvalRegressionReportDdl.build(schemaName));

        // 3. 创建索引
        String createIndexSql = buildCreateIndexSql(schemaName);
        jdbcTemplate.execute(createIndexSql);

        // 4. 初始化全文检索支持（添加 tsvector 列、索引、触发器）
        String initFullTextSearchSql = """
            -- 添加 tsvector 列用于全文检索
            ALTER TABLE %1$s.vector_store ADD COLUMN IF NOT EXISTS content_tsv tsvector;
            
            -- 创建 GIN 索引加速全文检索
            CREATE INDEX IF NOT EXISTS idx_%1$s_vector_store_content_tsv 
                ON %1$s.vector_store USING GIN (content_tsv);
            
            -- 创建触发器自动更新 tsvector
            DROP TRIGGER IF EXISTS tsvectorupdate_%1$s ON %1$s.vector_store;
            CREATE TRIGGER tsvectorupdate_%1$s 
                BEFORE INSERT OR UPDATE ON %1$s.vector_store
                FOR EACH ROW EXECUTE FUNCTION
                tsvector_update_trigger(content_tsv, 'pg_catalog.simple', content);
            
            -- 初始化现有数据的 tsvector
            UPDATE %1$s.vector_store SET content_tsv = to_tsvector('pg_catalog.simple', content);
            
            -- 启用 pg_trgm 扩展（用于模糊匹配）
            CREATE EXTENSION IF NOT EXISTS pg_trgm;
            
            -- 创建 trgm 索引加速模糊匹配
            CREATE INDEX IF NOT EXISTS idx_%1$s_vector_store_content_trgm 
                ON %1$s.vector_store USING GIN (content gin_trgm_ops);
            """.formatted(schemaName);
        jdbcTemplate.execute(initFullTextSearchSql);
        log.info("为租户 [{}] 初始化全文检索支持：content_tsv 列、GIN 索引、触发器、trgm 索引", schemaName);

        // 5. 启用 RLS 并创建策略（移除 postgres 后门，增加 WITH CHECK + FORCE RLS）
        // 注意：vector_store 表仅依赖 Schema 隔离，不使用 RLS（见第 82-90 行注释）
        String rlsSql = """
            ALTER TABLE %1$s.rag_document ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.rag_document FORCE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.doc_chunk ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.doc_chunk FORCE ROW LEVEL SECURITY;
            -- vector_store 不使用 RLS，仅通过 Schema 隔离；显式关闭以防被历史/外部脚本误启
            ALTER TABLE %1$s.vector_store DISABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.rag_session ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.rag_session FORCE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.rag_session_meta ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.rag_session_meta FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_document ON %1$s.rag_document;
            CREATE POLICY tenant_isolation_document ON %1$s.rag_document
                FOR ALL
                TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            DROP POLICY IF EXISTS tenant_isolation_chunk ON %1$s.doc_chunk;
            CREATE POLICY tenant_isolation_chunk ON %1$s.doc_chunk
                FOR ALL
                TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            DROP POLICY IF EXISTS tenant_isolation_session ON %1$s.rag_session;
            CREATE POLICY tenant_isolation_session ON %1$s.rag_session
                FOR ALL
                TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            DROP POLICY IF EXISTS tenant_isolation_session_meta ON %1$s.rag_session_meta;
            CREATE POLICY tenant_isolation_session_meta ON %1$s.rag_session_meta
                FOR ALL
                TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            """.formatted(schemaName);
        jdbcTemplate.execute(rlsSql);

        // 6. 授予专用用户对该 schema 的权限（深度防御：数据库层隔离）
        String grantSql = """
            GRANT USAGE ON SCHEMA %1$s TO company_rag_app;
            GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA %1$s TO company_rag_app;
            GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA %1$s TO company_rag_app;
            ALTER DEFAULT PRIVILEGES IN SCHEMA %1$s GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO company_rag_app;
            ALTER DEFAULT PRIVILEGES IN SCHEMA %1$s GRANT USAGE, SELECT ON SEQUENCES TO company_rag_app;
            """.formatted(schemaName);
        jdbcTemplate.execute(grantSql);
        log.info("已授予 company_rag_app 对 schema {} 的权限", schemaName);

        // 7. 更新租户记录
        tenant.setSchemaName(schemaName);
        tenantMapper.updateById(tenant);

        log.info("为租户[{}]创建独立Schema完成: {} | 已创建业务表和RLS策略", tenant.getTenantCode(), schemaName);
    }

    /**
     * 组装新建租户 schema 的业务建表 SQL（含评估结果表）。
     *
     * 评价功能依赖 answer_eval_result 表；若漏建，该租户在线/手动评估的
     * insert 会抛 "relation does not exist"，被落库侧静默吞掉，评估结果零落库。
     * 因此新租户建表必须与启动迁移（SchemaMigrationConfig）保持一致补齐该表。
     * 提取为 package-private 方法便于以纯单元测试校验 DDL 完整性。
     */
    String buildCreateTableSql(String schemaName) {
        return """
            CREATE TABLE IF NOT EXISTS %s.rag_document (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                file_name VARCHAR(256) NOT NULL,
                file_type VARCHAR(32),
                file_size BIGINT,
                file_path VARCHAR(512),
                title VARCHAR(256),
                chunk_count INTEGER DEFAULT 0,
                status INTEGER DEFAULT 0,
                publish_status VARCHAR(32) NOT NULL DEFAULT 'NONE',
                error_msg TEXT,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            CREATE TABLE IF NOT EXISTS %s.doc_chunk (
                id BIGSERIAL PRIMARY KEY,
                document_id BIGINT NOT NULL REFERENCES %s.rag_document(id) ON DELETE CASCADE,
                tenant_id BIGINT NOT NULL,
                chunk_index INTEGER NOT NULL,
                content TEXT NOT NULL,
                token_count INTEGER DEFAULT 0,
                split_strategy VARCHAR(32),
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            CREATE TABLE IF NOT EXISTS %s.vector_store (
                id UUID PRIMARY KEY,
                content TEXT,
                metadata JSONB,
                embedding vector(1024)
            );
            -- 注意：vector_store 表仅依赖 Schema 隔离，不使用 RLS
            -- 原因：PgVectorStore 通过 TenantAwareJdbcTemplate 直连 JDBC，
            -- 不经过 MyBatis 拦截器设置 app.tenant_id，
            -- 强加 RLS 会导致 current_tenant_id()=0，所有向量 tenant_id=0，
            -- 造成跨租户数据泄露 + 旧数据不可见
            CREATE TABLE IF NOT EXISTS %s.rag_session (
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
                feedback SMALLINT NOT NULL DEFAULT 0,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            CREATE TABLE IF NOT EXISTS %s.rag_session_meta (
                id BIGSERIAL PRIMARY KEY,
                session_id VARCHAR(128) NOT NULL,
                tenant_id BIGINT NOT NULL,
                user_id BIGINT,
                title VARCHAR(256),
                last_query TEXT,
                message_count INTEGER DEFAULT 0,
                is_deleted BOOLEAN DEFAULT FALSE,
                tags JSONB,
                metadata JSONB,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            CREATE TABLE IF NOT EXISTS %s.answer_eval_result (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                session_row_id BIGINT,
                query TEXT,
                context TEXT,
                answer TEXT,
                pass BOOLEAN NOT NULL,
                score DOUBLE PRECISION NOT NULL,
                relevancy_score DOUBLE PRECISION NOT NULL DEFAULT 0,
                correctness_score DOUBLE PRECISION NOT NULL DEFAULT 0,
                faithfulness_score DOUBLE PRECISION NOT NULL DEFAULT 0,
                source VARCHAR(16) NOT NULL,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            ALTER TABLE %s.answer_eval_result ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %s.answer_eval_result FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_answer_eval ON %s.answer_eval_result;
            CREATE POLICY tenant_isolation_answer_eval ON %s.answer_eval_result
                FOR ALL
                TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            GRANT USAGE, SELECT ON SEQUENCE %s.answer_eval_result_id_seq TO company_rag_app;
            CREATE TABLE IF NOT EXISTS %s.tool_approval_request (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                tool_name VARCHAR(64) NOT NULL,
                args_json TEXT,
                session_id VARCHAR(128),
                requester_user_id BIGINT,
                status VARCHAR(16) NOT NULL,
                result TEXT,
                requested_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                decided_at TIMESTAMP
            );
            ALTER TABLE %s.tool_approval_request ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %s.tool_approval_request FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_tool_approval ON %s.tool_approval_request;
            CREATE POLICY tenant_isolation_tool_approval ON %s.tool_approval_request
                FOR ALL
                TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            GRANT USAGE, SELECT ON SEQUENCE %s.tool_approval_request_id_seq TO company_rag_app;
            -- 审批异步化（方案 C 图挂起 + 框架原生 HITL）新增 8 列：
            -- 与存量租户迁移（bootstrap SchemaMigrationConfig）保持同一份列集合，
            -- 否则新建租户首次 GRAPH 落单即因缺列失败。索引统一归 buildCreateIndexSql。
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS tool_call_id VARCHAR(128);
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS thread_id VARCHAR(64);
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS approval_mode VARCHAR(16);
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_state VARCHAR(16);
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_attempts INT DEFAULT 0;
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_epoch INT DEFAULT 0;
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_started_at TIMESTAMP WITH TIME ZONE;
            ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS query_text TEXT;
            CREATE TABLE IF NOT EXISTS %s.document_pipeline_state (
                task_id UUID PRIMARY KEY,
                document_id BIGINT NOT NULL,
                tenant_id BIGINT NOT NULL,
                step VARCHAR(32) NOT NULL,
                status VARCHAR(32) NOT NULL,
                error_step VARCHAR(32),
                error_msg TEXT,
                retry_count INT NOT NULL DEFAULT 0,
                create_time TIMESTAMP NOT NULL DEFAULT now(),
                update_time TIMESTAMP NOT NULL DEFAULT now()
            );
            -- 文档入库分步状态表（异步分步 ETL 管线依赖，缺表会导致该租户上传即失败）
            ALTER TABLE %s.document_pipeline_state ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %s.document_pipeline_state FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_pipeline ON %s.document_pipeline_state;
            CREATE POLICY tenant_isolation_pipeline ON %s.document_pipeline_state
                FOR ALL
                TO company_rag_app
                USING (tenant_id = current_tenant_id())
                WITH CHECK (tenant_id = current_tenant_id());
            """.formatted(
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName
            );
    }

    /**
     * 组装新建租户 schema 的工作流基础设施表 DDL（company-rag-workflow 模块）。
     *
     * <p>使用字符串拼接（而非 {@code %s} 占位）渲染 schema 名，避免与 {@link #buildCreateTableSql}
     * 的精确占位计数纠缠；schema 名已在调用前校验格式，并在本方法内再次校验（防御性）。</p>
     *
     * <p>表结构与 design spec §5.1 一致：保留 {@code tenant_id} 列供审计；id 用 BIGSERIAL 以配合
     * 实体 {@code IdType.AUTO} 自增。RLS 与既有业务表同构，policy 基于 {@code current_tenant_id()}。</p>
     *
     * <p>DDL 文本取自 {@link WorkflowDdl} 单一来源：存量租户的启动兜底 runner
     * （bootstrap SchemaMigrationConfig）渲染同一份模板，避免两处结构漂移。</p>
     */
    String buildWorkflowTableSql(String schemaName) {
        if (schemaName == null || !schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
            throw new BizException("非法Schema名称: " + schemaName);
        }
        return WorkflowDdl.build(schemaName);
    }

    /**
     * 组装新建租户 schema 的审批分组两表 DDL（spec §3.3 路径 A）。
     *
     * <p>必须在此接入而非只靠启动 runner：runner 是 ApplicationRunner，仅启动时执行，
     * 运行中新建的租户要等下次重启才补齐，期间建分组审批单会直接撞 42703。
     * 依赖合法：ApproverGroupDdl 在 common，tenant 的内部依赖白名单只有 common。</p>
     */
    String buildApproverGroupTableSql(String schemaName) {
        if (schemaName == null || !schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
            throw new BizException("非法Schema名称: " + schemaName);
        }
        return ApproverGroupDdl.build(schemaName);
    }

    /**
     * 组装新建租户 schema 的评估结果表索引与全文检索相关 DDL，此处仅建索引。
     *
     * 新增表后同步增加索引，并保证占位符数量与 .formatted 实参一致。
     */
    String buildCreateIndexSql(String schemaName) {
        return """
            CREATE INDEX IF NOT EXISTS idx_%s_doc_tenant ON %s.rag_document(tenant_id);
            CREATE INDEX IF NOT EXISTS idx_%s_chunk_document ON %s.doc_chunk(document_id);
            CREATE INDEX IF NOT EXISTS idx_%s_chunk_content_trgm ON %s.doc_chunk USING gin (content gin_trgm_ops);
            CREATE INDEX IF NOT EXISTS idx_%s_document_title_trgm ON %s.rag_document USING gin (title gin_trgm_ops);
            CREATE INDEX IF NOT EXISTS idx_%s_session_tenant ON %s.rag_session(tenant_id, session_id);
            CREATE INDEX IF NOT EXISTS idx_%s_session_feedback ON %s.rag_session(tenant_id, feedback);
            CREATE INDEX IF NOT EXISTS idx_%s_vector_store_embedding ON %s.vector_store
                USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);
            CREATE INDEX IF NOT EXISTS idx_%s_answer_eval_tenant_time
                ON %s.answer_eval_result (tenant_id, create_time DESC);
            CREATE INDEX IF NOT EXISTS idx_%s_tool_approval_status
                ON %s.tool_approval_request (tenant_id, status);
            CREATE INDEX IF NOT EXISTS idx_%s_tool_approval_time
                ON %s.tool_approval_request (tenant_id, requested_at DESC);
            -- 审批异步化新增：tool_call_id 唯一索引保证单次工具调用只落一单（幂等）；
            -- thread_id 索引供 resume 按业务键反查审批单。
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%s_tool_approval_toolcall
                ON %s.tool_approval_request (tenant_id, tool_call_id);
            CREATE INDEX IF NOT EXISTS idx_%s_tool_approval_thread
                ON %s.tool_approval_request (tenant_id, thread_id);
            CREATE INDEX IF NOT EXISTS idx_%s_pipeline_tenant
                ON %s.document_pipeline_state (tenant_id);
            CREATE INDEX IF NOT EXISTS idx_%s_pipeline_status
                ON %s.document_pipeline_state (status);
            """.formatted(
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName,
                schemaName, schemaName, schemaName, schemaName
            );
    }

    @Override
    public List<User> getUsersByTenant(Long tenantId) {
        List<Long> userIds = userTenantRelMapper.findUserIdsByTenantId(tenantId);
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return userMapper.selectBatchIds(userIds);
    }

    @Override
    @Transactional
    public Tenant createTenantWithSchema(Tenant tenant) {
        // 1. 检查 tenantCode 是否已存在
        Tenant existingTenant = tenantMapper.selectOne(
            new LambdaQueryWrapper<Tenant>().eq(Tenant::getTenantCode, tenant.getTenantCode()));
        if (existingTenant != null) {
            throw new BizException("租户编码已存在：" + tenant.getTenantCode());
        }

        // 2. 设置默认值
        if (tenant.getStatus() == null) {
            tenant.setStatus(1);
        }

        // 3. 保存租户记录
        tenantMapper.insert(tenant);

        try {
            // 4. 创建 Schema 和业务表
            createTenantSchema(tenant);

            // 5. 自动关联当前登录用户（创建者）
            // 通过 SecurityContextHolder 获取当前登录用户
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getPrincipal() instanceof SecurityUser) {
                SecurityUser currentUser = (SecurityUser) authentication.getPrincipal();
                // 建立用户 - 租户关联
                UserTenantRel rel = new UserTenantRel();
                rel.setUserId(currentUser.getUserId());
                rel.setTenantId(tenant.getId());
                userTenantRelMapper.insert(rel);
                log.info("已自动关联当前用户与租户：userId={}, tenantId={}", 
                    currentUser.getUserId(), tenant.getId());
            } else {
                log.warn("当前用户未认证，跳过用户 - 租户关联");
            }

            log.info("租户 [{}] 创建成功，Schema: {}", 
                tenant.getTenantCode(), tenant.getSchemaName());
        } catch (Exception e) {
            log.error("租户 [{}] 创建失败，将回滚事务", tenant.getTenantCode(), e);
            throw new BizException("创建租户失败：" + e.getMessage());
        }

        return tenant;
    }

    @Override
    public List<Tenant> getAllTenants() {
        return tenantMapper.selectList(new LambdaQueryWrapper<Tenant>().orderByDesc(Tenant::getCreateTime));
    }

    @Override
    public List<Tenant> getTenantsByCurrentUser() {
        // 1. 获取当前登录用户
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof SecurityUser)) {
            log.warn("当前用户未认证");
            return List.of();
        }
        
        SecurityUser securityUser = (SecurityUser) authentication.getPrincipal();
        String role = securityUser.getRole();
        
        // 2. 如果是 admin 用户，返回所有租户
        if ("admin".equals(role)) {
            log.info("admin 用户查看所有租户");
            return getAllTenants();
        }
        
        // 3. 普通用户只能看到其关联的租户
        List<Long> tenantIds = securityUser.getTenantIds();
        if (tenantIds == null || tenantIds.isEmpty()) {
            log.warn("用户没有关联任何租户：userId={}", securityUser.getUserId());
            return List.of();
        }
        
        log.info("普通用户查看关联的租户：userId={}, tenantIds={}", securityUser.getUserId(), tenantIds);
        return tenantMapper.selectList(
            new LambdaQueryWrapper<Tenant>()
                .in(Tenant::getId, tenantIds)
                .orderByDesc(Tenant::getCreateTime)
        );
    }

    @Override
    @Transactional
    public boolean deleteTenantWithSchema(Long tenantId) {
        // 1. 查询租户信息
        Tenant tenant = tenantMapper.selectById(tenantId);
        if (tenant == null) {
            log.warn("租户不存在：{}", tenantId);
            return false;
        }

        String schemaName = tenant.getSchemaName();
        if (schemaName == null || schemaName.isEmpty()) {
            log.error("租户 Schema 名称为空：{}", tenantId);
            return false;
        }

        try {
            // 2. 级联删除 Schema（自动删除该 Schema 下的所有表和数据）
            log.info("正在删除租户 [{}] 的 Schema: {}", tenant.getTenantCode(), schemaName);
            jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
            log.info("已删除租户 [{}] 的 Schema: {}", tenant.getTenantCode(), schemaName);

            // 3. 删除用户-租户关联记录
            // 使用 JdbcTemplate 绕过 MyBatis-Plus 多租户拦截器
            int deletedRels = jdbcTemplate.update("DELETE FROM sys_user_tenant_rel WHERE tenant_id = ?", tenantId);
            log.info("已删除租户 [{}] 的用户关联记录，共 {} 条", tenant.getTenantCode(), deletedRels);

            // 4. 删除租户记录
            tenantMapper.deleteById(tenantId);
            log.info("已删除租户记录：{} (ID={})", tenant.getTenantCode(), tenantId);

            log.info("租户 [{}] 删除成功", tenant.getTenantCode());
            return true;
        } catch (Exception e) {
            log.error("租户 [{}] 删除失败", tenant.getTenantCode(), e);
            throw new BizException("删除租户失败：" + e.getMessage());
        }
    }

    @Override
    public SecurityUser loadSecurityUserByUsername(String username) {
        User user = userMapper.findByUsername(username);
        if (user == null) {
            throw BizException.unauthorized("用户名或密码错误");
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw BizException.unauthorized("账户已被禁用");
        }
        List<Long> tenantIds = userTenantRelMapper.findTenantIdsByUserId(user.getId());
        if (tenantIds == null || tenantIds.isEmpty()) {
            throw BizException.unauthorized("用户没有关联任何租户");
        }
        Long defaultTenantId = tenantIds.get(0);
        return new SecurityUser(
                user.getId(),
                defaultTenantId,
                tenantIds,
                user.getUsername(),
                user.getPassword(),
                user.getRole(),
                user.getStatus() == 1
        );
    }

    @Override
    public SecurityUser loadSecurityUserById(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw BizException.unauthorized("用户不存在");
        }
        List<Long> tenantIds = userTenantRelMapper.findTenantIdsByUserId(userId);
        if (tenantIds == null || tenantIds.isEmpty()) {
            throw BizException.unauthorized("用户没有关联任何租户");
        }
        Long defaultTenantId = tenantIds.get(0);
        return new SecurityUser(
                user.getId(),
                defaultTenantId,
                tenantIds,
                user.getUsername(),
                user.getPassword(),
                user.getRole(),
                user.getStatus() == 1
        );
    }

    @Override
    public void recordAuditLog(String actionType, String targetType, String targetId, String detail) {
        // 委托 AuditLogServiceImpl 落库（4 参兼容入口，无归属信息走同步）
        auditLogService.recordAuditLog(actionType, targetType, targetId, detail);
    }
}
