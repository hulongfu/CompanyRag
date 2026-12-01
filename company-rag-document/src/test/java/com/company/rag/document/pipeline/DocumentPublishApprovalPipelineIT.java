package com.company.rag.document.pipeline;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.document.service.impl.DocumentPublishServiceImpl;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.tenant.interceptor.TenantSchemaInterceptor;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 文档发布审批闭环的阶段①端到端窄集成测试（真 PG + pgvector，手动装配，不加载 Spring 上下文）。
 *
 * <p>单测只能证明「每个分支写对了」，证明不了 <b>document_pipeline_state / rag_document.publish_status /
 * doc_chunk / vector_store 四者最终一致</b> —— 而四者不一致正是本期全部风险的落点。
 * 本测试对设计 §11 的三条禁止迁移逐条给红灯，并断言「延迟向量化」的本质：审批通过前 vector_store 必须 0 行。</p>
 *
 * <p>装配范式对齐 {@code WorkflowInfraIntegrationIT}：PostgreSQLContainer → Hikari →
 * 带 {@link TenantSchemaInterceptor} 的 SqlSessionFactory → 直接 new 出各 service。
 * 只把外部依赖（EmbeddingModel、Tika 解析）替换为桩，状态机与写库逻辑全部走真实实现。
 * workflow 两表不在本模块，跨模块（审批单）一致性断言留给部署手工验证。</p>
 */
@Tag("integration-test")
class DocumentPublishApprovalPipelineIT {

    private static final Long TENANT_ID = 7L;
    private static final String SCHEMA = "tenant_7";

    static PostgreSQLContainer<?> pg;
    static HikariDataSource hikari;
    static JdbcTemplate jdbc;
    static DocumentMapper documentMapper;
    static DocumentChunkMapper chunkMapper;
    static DocumentPipelineStateMapper stateMapper;
    static DocumentPublishService publishService;
    static DocumentPipelineServiceImpl pipelineService;
    static PipelineStepExecutorTemplate template;

    @BeforeAll
    static void setUp() throws Exception {
        pg = new PostgreSQLContainer<>("pgvector/pgvector:pg16");
        pg.start();

        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(pg.getJdbcUrl());
        cfg.setUsername(pg.getUsername());
        cfg.setPassword(pg.getPassword());
        cfg.setMaximumPoolSize(5);
        hikari = new HikariDataSource(cfg);

        try (Statement st = hikari.getConnection().createStatement()) {
            st.execute("CREATE EXTENSION IF NOT EXISTS vector");
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
            st.execute("CREATE TABLE " + SCHEMA + ".rag_document ("
                    + "id BIGSERIAL PRIMARY KEY, tenant_id BIGINT NOT NULL, file_name VARCHAR(256) NOT NULL, "
                    + "file_type VARCHAR(32), file_size BIGINT, file_path VARCHAR(512), title VARCHAR(256), "
                    + "chunk_count INTEGER DEFAULT 0, status INTEGER DEFAULT 0, "
                    + "publish_status VARCHAR(32) NOT NULL DEFAULT 'NONE', error_msg TEXT, "
                    + "create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
            st.execute("CREATE TABLE " + SCHEMA + ".doc_chunk ("
                    + "id BIGSERIAL PRIMARY KEY, document_id BIGINT NOT NULL, tenant_id BIGINT NOT NULL, "
                    + "chunk_index INTEGER NOT NULL, content TEXT NOT NULL, token_count INTEGER DEFAULT 0, "
                    + "split_strategy VARCHAR(32), create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
            st.execute("CREATE TABLE " + SCHEMA + ".document_pipeline_state ("
                    + "task_id UUID PRIMARY KEY, document_id BIGINT NOT NULL, tenant_id BIGINT NOT NULL, "
                    + "step VARCHAR(32) NOT NULL, status VARCHAR(32) NOT NULL, error_step VARCHAR(32), "
                    + "error_msg TEXT, retry_count INT NOT NULL DEFAULT 0, "
                    + "create_time TIMESTAMP NOT NULL DEFAULT now(), update_time TIMESTAMP NOT NULL DEFAULT now())");
            st.execute("CREATE TABLE " + SCHEMA + ".vector_store ("
                    + "id UUID PRIMARY KEY, content TEXT, metadata JSONB, embedding vector(4), chunk_id BIGINT)");
            st.execute("CREATE UNIQUE INDEX idx_it_vector_chunk ON " + SCHEMA
                    + ".vector_store (chunk_id) WHERE chunk_id IS NOT NULL");
            // R14 交叉校验用的审批单表（只建补偿判据涉及的列）
            st.execute("CREATE TABLE " + SCHEMA + ".workflow_approval_task ("
                    + "id BIGSERIAL PRIMARY KEY, tenant_id BIGINT NOT NULL, document_id BIGINT NOT NULL, "
                    + "status VARCHAR(32) NOT NULL)");
            // 补偿扫描以 public.sys_tenant 为租户清单来源（RLS 下必须知道每 schema 的 tenant_id）
            st.execute("CREATE TABLE IF NOT EXISTS public.sys_tenant (id BIGINT PRIMARY KEY, schema_name VARCHAR(64))");
            st.execute("INSERT INTO public.sys_tenant (id, schema_name) VALUES (7, 'tenant_7') "
                    + "ON CONFLICT (id) DO NOTHING");
        }

        // 取连接即按 TenantContext 设 search_path：让 JdbcTemplate 与 MyBatis 走同一套路由，
        // 使 assertFailClosed 的 current_schema() 双校验在测试里是真实校验而非桩
        DataSource routing = new SchemaRoutingDataSource(hikari);
        jdbc = new JdbcTemplate(routing);

        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(routing);
        // 与 application.yml 的 mybatis-plus.type-handlers-package 保持一致，否则 UUID 主键 insert 报错
        factory.setTypeHandlersPackage("com.company.rag.document.handler");
        com.baomidou.mybatisplus.core.MybatisConfiguration mybatisConf =
                new com.baomidou.mybatisplus.core.MybatisConfiguration();
        // 与生产 application.yml 一致，避免下划线列名映射差异造成假绿灯
        mybatisConf.setMapUnderscoreToCamelCase(true);
        factory.setConfiguration(mybatisConf);
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantSchemaInterceptor());
        factory.setPlugins(interceptor);
        SqlSessionFactory ssf = factory.getObject();
        ssf.getConfiguration().addMapper(DocumentMapper.class);
        ssf.getConfiguration().addMapper(DocumentChunkMapper.class);
        ssf.getConfiguration().addMapper(DocumentPipelineStateMapper.class);
        SqlSession session = ssf.openSession(true); // autoCommit
        documentMapper = session.getMapper(DocumentMapper.class);
        chunkMapper = session.getMapper(DocumentChunkMapper.class);
        stateMapper = session.getMapper(DocumentPipelineStateMapper.class);

        publishService = new DocumentPublishServiceImpl(documentMapper, chunkMapper, event -> {
        });
        template = buildTemplate();
        pipelineService = new DocumentPipelineServiceImpl(documentMapper, stateMapper,
                mock(AsyncDocumentPipelineExecutor.class), template, publishService);
    }

    @AfterAll
    static void tearDown() {
        if (hikari != null) {
            hikari.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    @BeforeEach
    void resetRows() {
        ctx();
        jdbc.update("DELETE FROM " + SCHEMA + ".vector_store");
        jdbc.update("DELETE FROM " + SCHEMA + ".doc_chunk");
        jdbc.update("DELETE FROM " + SCHEMA + ".document_pipeline_state");
        jdbc.update("DELETE FROM " + SCHEMA + ".rag_document");
        jdbc.update("DELETE FROM " + SCHEMA + ".workflow_approval_task");
    }

    @AfterEach
    void clearCtx() {
        TenantContext.clear();
    }

    static void ctx() {
        TenantContext.setTenantId(TENANT_ID);
        TenantContext.setSchema(SCHEMA);
    }

    /**
     * 组装真实管道模板：解析/入库用桩（不参与发布态），切分桩真实写 doc_chunk（chunk 就绪判据依赖它），
     * 向量化用真实 {@link VectorizeStep} + 桩 EmbeddingModel —— 只替换外部模型调用，不替换写库与状态机。
     */
    private static PipelineStepExecutorTemplate buildTemplate() throws Exception {
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f, 0.3f, 0.4f});

        ParseStepFileRef parseStep = mock(ParseStepFileRef.class);
        when(parseStep.name()).thenReturn("PARSE");

        ChunkStep chunkStep = mock(ChunkStep.class);
        when(chunkStep.name()).thenReturn("CHUNK");
        doAnswer((Answer<Void>) inv -> {
            PipelineTask t = inv.getArgument(0);
            for (int i = 0; i < 3; i++) {
                jdbc.update("INSERT INTO " + SCHEMA + ".doc_chunk "
                                + "(document_id, tenant_id, chunk_index, content) VALUES (?, ?, ?, ?)",
                        t.getDocumentId(), TENANT_ID, i, "chunk-content-" + i);
            }
            return null;
        }).when(chunkStep).execute(any(PipelineTask.class));

        IngestStep ingestStep = mock(IngestStep.class);
        when(ingestStep.name()).thenReturn("INGEST");

        VectorizeStep vectorizeStep = new VectorizeStep(documentMapper, chunkMapper,
                new EmbeddingGateway(embeddingModel), jdbc);

        // 真实重试器，但次数收敛为 1、间隔 0：集成测试不测重试节奏
        DocumentPipelineRecover recover = new DocumentPipelineRecover();
        ReflectionTestUtils.setField(recover, "retryIntervalMs", 0L);
        ReflectionTestUtils.setField(recover, "defaultMaxAttempts", 1);
        ReflectionTestUtils.setField(recover, "vectorizeMaxAttempts", 1);

        return new PipelineStepExecutorTemplate(stateMapper, documentMapper, recover, jdbc,
                parseStep, chunkStep, ingestStep, vectorizeStep, publishService, event -> {
        }, new DocumentPipelineMetrics(new SimpleMeterRegistry(),
                List.of(parseStep, chunkStep, ingestStep, vectorizeStep)));
    }

    private static void approvalEnabled(boolean enabled) {
        ReflectionTestUtils.setField(template, "approvalEnabled", enabled);
    }

    /** 一条已就绪（未跑管道）的文档与其管道任务。 */
    record Prepared(UUID taskId, Long docId) {

        PipelineTask task() {
            return PipelineTask.builder()
                    .taskId(taskId).documentId(docId).tenantId(TENANT_ID)
                    .expectedSchema(SCHEMA).fileRef("/tmp/kb.pdf").fileName("kb.pdf")
                    .tenantSnapshot(TenantContextSnapshot.of(TENANT_ID, SCHEMA))
                    .build();
        }
    }

    /** 建文档 + 建管道状态记录（等价于上传入口的同步部分）。 */
    private static Prepared givenPreparedDocument() {
        ctx();
        org.springframework.jdbc.support.KeyHolder key =
                new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO " + SCHEMA + ".rag_document (tenant_id, file_name, file_path, status) "
                            + "VALUES (?, 'kb.pdf', '/tmp/kb.pdf', 0)",
                    new String[]{"id"});
            ps.setLong(1, TENANT_ID);
            return ps;
        }, key);
        Long docId = key.getKey().longValue();
        UUID taskId = UUID.randomUUID();
        DocumentPipelineState state = new DocumentPipelineState();
        state.setTaskId(taskId);
        state.setDocumentId(docId);
        state.setTenantId(TENANT_ID);
        state.setStep("PARSE");
        state.setStatus(PipelineStatus.PENDING.name());
        state.setRetryCount(0);
        state.setCreateTime(LocalDateTime.now());
        state.setUpdateTime(LocalDateTime.now());
        stateMapper.insert(state);
        return new Prepared(taskId, docId);
    }

    private static String publishStatus(Long docId) {
        return jdbc.queryForObject("SELECT publish_status FROM " + SCHEMA + ".rag_document WHERE id = ?",
                String.class, docId);
    }

    private static String pipelineStatus(UUID taskId) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".document_pipeline_state WHERE task_id = ?",
                String.class, taskId);
    }

    private static long vectorRows(Long docId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + SCHEMA + ".vector_store v "
                + "JOIN " + SCHEMA + ".doc_chunk c ON c.id = v.chunk_id WHERE c.document_id = ?", Long.class, docId);
        return n == null ? 0L : n;
    }

    /**
     * 前置段跑完（审批开关开）：进度停在待审批、发布态待审批、chunk 已落库，
     * 且 vector_store 必须 0 行 —— 「延迟向量化」的本质断言，一旦有人把向量化挪回前置段立即红灯。
     */
    @Test
    void preFlowWithApprovalOn_stopsBeforeVectorization() {
        approvalEnabled(true);
        Prepared doc = givenPreparedDocument();
        ctx();

        template.processTask(doc.task());

        ctx();
        assertThat(pipelineStatus(doc.taskId())).isEqualTo(PipelineStatus.PENDING_APPROVAL.name());
        assertThat(publishStatus(doc.docId())).isEqualTo(DocumentPublishService.PENDING_APPROVAL);
        Long chunks = jdbc.queryForObject("SELECT COUNT(*) FROM " + SCHEMA + ".doc_chunk WHERE document_id = ?",
                Long.class, doc.docId());
        assertThat(chunks).isEqualTo(3L);
        assertThat(vectorRows(doc.docId())).isZero();
    }

    /**
     * 审批通过 → 后置段：进度 SUCCESS、发布态 PUBLISHED、向量已写入。
     * 这是审批闭环唯一「让文档可检索」的路径，四者必须同时到位。
     */
    @Test
    void approvalPasses_postFlowPublishesAndVectorizes() {
        approvalEnabled(true);
        Prepared doc = givenPreparedDocument();
        ctx();
        template.processTask(doc.task());

        // 等价于 applyResult 节点在审批通过后的动作：先置生效中，再续跑后置段
        ctx();
        publishService.markPublishing(doc.docId(), TENANT_ID);
        assertThat(publishStatus(doc.docId())).isEqualTo(DocumentPublishService.PUBLISHING);

        ctx();
        PipelineStatus terminal = pipelineService.resumeVectorize(doc.taskId(), TENANT_ID);

        ctx();
        assertThat(terminal).isEqualTo(PipelineStatus.SUCCESS);
        assertThat(pipelineStatus(doc.taskId())).isEqualTo(PipelineStatus.SUCCESS.name());
        assertThat(publishStatus(doc.docId())).isEqualTo(DocumentPublishService.PUBLISHED);
        assertThat(vectorRows(doc.docId())).isEqualTo(3L);
    }

    /**
     * 三条禁止迁移（设计 §11）：必须抛 {@link BizException} 且库中状态未被改写。
     * 任何一条被放开，都会出现「已上架文档被重新拉回待审批」这类不可逆的数据错乱。
     */
    @Test
    void forbiddenTransitions_areRejectedAndLeaveStatusUntouched() {
        // ① PUBLISHED → PENDING_APPROVAL
        Long d1 = givenPreparedDocument().docId();
        jdbc.update("UPDATE " + SCHEMA + ".rag_document SET publish_status = 'PUBLISHED' WHERE id = ?", d1);
        assertThatThrownBy(() -> publishService.markPendingApproval(d1, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法的发布态迁移");
        assertThat(publishStatus(d1)).isEqualTo(DocumentPublishService.PUBLISHED);

        // ② EXPIRED → PUBLISHING
        Long d2 = givenPreparedDocument().docId();
        jdbc.update("UPDATE " + SCHEMA + ".rag_document SET publish_status = 'EXPIRED' WHERE id = ?", d2);
        assertThatThrownBy(() -> publishService.markPublishing(d2, TENANT_ID))
                .isInstanceOf(BizException.class);
        assertThat(publishStatus(d2)).isEqualTo(DocumentPublishService.EXPIRED);

        // ③ PUBLISHING → PENDING_APPROVAL（并发重复送审的典型倒流）
        Long d3 = givenPreparedDocument().docId();
        jdbc.update("UPDATE " + SCHEMA + ".rag_document SET publish_status = 'PUBLISHING' WHERE id = ?", d3);
        assertThatThrownBy(() -> publishService.markPendingApproval(d3, TENANT_ID))
                .isInstanceOf(BizException.class);
        assertThat(publishStatus(d3)).isEqualTo(DocumentPublishService.PUBLISHING);
    }

    /**
     * 后置段准入只看管道进度：已 SUCCESS 的任务重复续跑必须被拒（防重复向量化与发布态倒流）。
     */
    @Test
    void postFlowAdmission_rejectsAlreadySucceededTask() {
        approvalEnabled(true);
        Prepared doc = givenPreparedDocument();
        ctx();
        template.processTask(doc.task());
        ctx();
        publishService.markPublishing(doc.docId(), TENANT_ID);
        ctx();
        pipelineService.resumeVectorize(doc.taskId(), TENANT_ID);

        ctx();
        assertThatThrownBy(() -> pipelineService.resumeVectorize(doc.taskId(), TENANT_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("仅待审批/向量化中的任务可续跑后置段");
        assertThat(publishStatus(doc.docId())).isEqualTo(DocumentPublishService.PUBLISHED);
    }

    /**
     * 免审开关（关）：前置段一路跑到向量化并直接上架，发布态必须为 PUBLISHED（修 S3 的回归红灯）。
     */
    @Test
    void approvalDisabled_publishesDirectly() {
        approvalEnabled(false);
        Prepared doc = givenPreparedDocument();
        ctx();

        template.processTask(doc.task());

        ctx();
        assertThat(pipelineStatus(doc.taskId())).isEqualTo(PipelineStatus.SUCCESS.name());
        assertThat(publishStatus(doc.docId())).isEqualTo(DocumentPublishService.PUBLISHED);
        assertThat(vectorRows(doc.docId())).isEqualTo(3L);
    }

    /**
     * R12 补偿对账真库路径：state=SUCCESS 但 publish_status 悬空 PUBLISHING（向量已写、状态未翻）。
     *
     * <p>必须在<b>无租户上下文的线程</b>上调 dispatch（等价于生产的补偿线程池），
     * 才能证明 dispatch 内部 apply 快照真的把 UPDATE 路由进了租户 schema：
     * 缺 apply 时 {@code SchemaRoutingDataSource}/{@link TenantSchemaInterceptor} 会 fail-closed
     * 拒连或落到 public，UPDATE 失败被 dispatch 吞掉，发布态停留 PUBLISHING → 本用例红灯。
     * 这是单测（mock 掉 publishService）覆盖不到的部分。</p>
     */
    @Test
    void r12DanglingPublishing_compensationReconcilesOnContextlessThread() {
        approvalEnabled(true);
        Prepared doc = givenPreparedDocument();
        ctx();
        template.processTask(doc.task());
        ctx();
        publishService.markPublishing(doc.docId(), TENANT_ID);
        // 造悬空态：后置段已完成（state=SUCCESS）但发布态没翻 —— dispatch 的 R12 输入
        jdbc.update("UPDATE " + SCHEMA + ".document_pipeline_state SET status = 'SUCCESS' WHERE task_id = ?",
                doc.taskId());

        DocumentPipelineCompensation compensation = new DocumentPipelineCompensation(
                jdbc, mock(DocumentPipelineProcessor.class), publishService,
                mock(DocumentPipelineService.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        // 模拟补偿线程池线程：进入 dispatch 前绝不带任何租户上下文
        TenantContext.clear();
        compensation.dispatch(new DocumentPipelineCompensation.CompensationRow(
                doc.taskId(), doc.docId(), TENANT_ID, SCHEMA,
                PipelineStatus.SUCCESS.name(), "VECTORIZE", "/tmp/kb.pdf",
                DocumentPublishService.PUBLISHING, false));

        // dispatch 处置完必须清理线程上下文（线程复用防串扰）
        assertThat(TenantContext.getTenantId()).isNull();
        assertThat(TenantContext.getSchema()).isNull();

        ctx();
        assertThat(publishStatus(doc.docId())).isEqualTo(DocumentPublishService.PUBLISHED);
    }

    /**
     * R14 判据护栏真库路径：审批单还在 PENDING 时，即使发布态悬空 PUBLISHING 也绝不允许自动重投。
     *
     * <p>重投会跑完向量化并 markPublished，使后续真审批必然撞 {@code PUBLISHED -> PUBLISHING} 非法迁移，
     * 审批单被回滚成 PENDING 后永久变成不可审批的死单（真机实测踩过）。
     * 判据来自 collectRows 的 EXISTS 子查询，必须在真库上验证，mock 结果集证明不了 SQL 正确。</p>
     */
    @Test
    void r14WithLivePendingTicket_compensationLeavesDanglingPublishingAlone() {
        approvalEnabled(true);
        Prepared doc = givenPreparedDocument();
        ctx();
        template.processTask(doc.task());
        ctx();
        // 造异常来源：决策并未提交（审批单还 PENDING），发布态却被旁路改成了 PUBLISHING
        jdbc.update("UPDATE " + SCHEMA + ".rag_document SET publish_status = 'PUBLISHING' WHERE id = ?",
                doc.docId());
        jdbc.update("INSERT INTO " + SCHEMA + ".workflow_approval_task (tenant_id, document_id, status) "
                + "VALUES (?, ?, 'PENDING')", TENANT_ID, doc.docId());

        DocumentPipelineCompensation compensation = new DocumentPipelineCompensation(
                jdbc, mock(DocumentPipelineProcessor.class), publishService,
                mock(DocumentPipelineService.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        List<DocumentPipelineCompensation.CompensationRow> rows =
                compensation.collectRows(SCHEMA, TENANT_ID, true);
        DocumentPipelineCompensation.CompensationRow row = rows.stream()
                .filter(r -> r.taskId().equals(doc.taskId()))
                .findFirst().orElseThrow();
        assertThat(row.hasPendingTicket()).isTrue();

        TenantContext.clear();
        compensation.dispatch(row);

        // 既没被抢先上架，也没被回退：状态原样交人工审批收敛
        ctx();
        assertThat(publishStatus(doc.docId())).isEqualTo(DocumentPublishService.PUBLISHING);
        assertThat(pipelineStatus(doc.taskId())).isEqualTo(PipelineStatus.PENDING_APPROVAL.name());
    }

    /** 审批单已 APPROVED（决策已提交）时，判据必须报「无在途单」，R14 才允许按原设计自动重投。 */
    @Test
    void r14WithApprovedTicket_collectRowsReportsNoPendingTicket() {
        approvalEnabled(true);
        Prepared doc = givenPreparedDocument();
        ctx();
        template.processTask(doc.task());
        ctx();
        jdbc.update("UPDATE " + SCHEMA + ".rag_document SET publish_status = 'PUBLISHING' WHERE id = ?",
                doc.docId());
        jdbc.update("INSERT INTO " + SCHEMA + ".workflow_approval_task (tenant_id, document_id, status) "
                + "VALUES (?, ?, 'APPROVED')", TENANT_ID, doc.docId());

        DocumentPipelineCompensation compensation = new DocumentPipelineCompensation(
                jdbc, mock(DocumentPipelineProcessor.class), publishService,
                mock(DocumentPipelineService.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        assertThat(compensation.collectRows(SCHEMA, TENANT_ID, true).stream()
                .filter(r -> r.taskId().equals(doc.taskId()))
                .findFirst().orElseThrow().hasPendingTicket()).isFalse();
    }

    /**
     * 取连接即按 TenantContext 设 search_path 的数据源包装。
     * 生产由 TenantSchemaInterceptor 在每条 MyBatis 语句前设置；JdbcTemplate 不经过该拦截器，
     * 测试里用本包装统一两条路径，避免「测试通过但生产 schema 不符」的假绿灯。
     */
    static class SchemaRoutingDataSource extends DelegatingDataSource {

        SchemaRoutingDataSource(DataSource target) {
            super(target);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return route(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return route(super.getConnection(username, password));
        }

        private Connection route(Connection con) throws SQLException {
            String schema = TenantContext.getSchema();
            Long tenantId = TenantContext.getTenantId();
            if (schema == null || !schema.matches("^[a-zA-Z_][a-zA-Z0-9_]*$") || tenantId == null) {
                con.close();
                throw new SQLException("测试数据源要求合法的租户上下文，当前 schema=" + schema);
            }
            try (Statement st = con.createStatement()) {
                st.execute("SET search_path TO " + schema + ", public");
                st.execute("SET app.tenant_id = " + tenantId);
            }
            return con;
        }
    }
}
