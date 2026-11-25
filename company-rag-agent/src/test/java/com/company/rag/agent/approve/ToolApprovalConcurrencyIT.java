package com.company.rag.agent.approve;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.interceptor.TenantSchemaInterceptor;
import com.company.rag.tenant.service.impl.TenantServiceImpl;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审批单并发抢占与 RLS 的<b>真 PG</b> 集成测试（spec §7-8 / §7-5 / §7-22 / §7-23 / §7-4）。
 *
 * <p><b>为什么必须有这个 IT</b>：{@code AgentApprovalResumeEndToEndTest} 的内存审批单表用
 * {@code synchronized} 方法复刻语义，结构上就复现不了数据库的真实行为——{@code claimResume} 的互斥
 * 靠的是 PostgreSQL <b>行锁 + 拿到锁后重新求值 WHERE</b>：第二个并发 UPDATE 会阻塞到第一个提交，
 * 再按 {@code resume_state IN ('NONE','FAILED')} 重判而落空。内存 fake 里「同时只有一个抢到」
 * 是被 synchronized 强制出来的，不是被测 SQL 证明的。RLS 的 {@code USING}/{@code WITH CHECK}
 * 同理只能在真库上验行为。</p>
 *
 * <p><b>DDL 不另抄一份</b>：建表与索引语句用反射从生产唯一来源
 * {@code TenantServiceImpl.buildCreateTableSql} / {@code buildCreateIndexSql} 的返回文本里
 * 按分号切出含 {@code tool_approval_request} 的语句原样执行。抄一份 DDL 会让本 IT 在
 * 「生产改列、测试忘跟」时继续绿灯，恰好丢掉最该抓的回归。</p>
 *
 * <p><b>RLS 必须用非特权身份</b>：Testcontainers 默认连接是 superuser，PG 对 superuser
 * 无条件跳过 RLS（即使 {@code FORCE ROW LEVEL SECURITY}）。故 Mapper 挂在 policy
 * {@code TO} 子句同名角色 {@code company_rag_app} 的数据源上，与生产连接身份一致；
 * 造数与断言才用 superuser 连接。</p>
 */
@Tag("integration-test")
class ToolApprovalConcurrencyIT {

    private static final String SCHEMA = "tenant_appr_it";
    /** 必须与 policy 的 TO 子句角色名逐字一致（TenantServiceImpl 建表段硬编码） */
    private static final String APP_ROLE = "company_rag_app";
    private static final String APP_PASSWORD = "***";
    private static final long TENANT_A = 1001L;
    private static final long TENANT_B = 2002L;
    private static final long REQUESTER_USER = 42L;
    private static final int MAX_ATTEMPTS = 3;
    /** 僵尸判定阈值（分钟），与 {@code ApprovalProperties.resumeZombieMinutes} 默认值一致。 */
    private static final int ZOMBIE_MINUTES = 5;

    /** policy 表达式依赖的辅助函数，取自 sql/init.sql（生产由 init.sql 建在 public） */
    private static final String CURRENT_TENANT_ID_FN = """
            CREATE OR REPLACE FUNCTION public.current_tenant_id() RETURNS BIGINT AS $$
            BEGIN
                RETURN COALESCE(current_setting('app.tenant_id', true)::BIGINT, 0);
            END;
            $$ LANGUAGE plpgsql STABLE
            """;

    static PostgreSQLContainer<?> pg;
    /** superuser：只负责建 schema / 角色 / 执行 DDL / 造数与断言（会绕过 RLS） */
    static HikariDataSource superDs;
    /** 非特权应用身份：Mapper 挂在这里，RLS 才会真正生效 */
    static HikariDataSource appDs;
    static SqlSessionFactory sessionFactory;
    static ExecutorService pool;

    @BeforeAll
    static void setUp() throws Exception {
        pg = new PostgreSQLContainer<>("postgres:16-alpine");
        pg.start();
        superDs = dataSource(pg.getUsername(), pg.getPassword(), 4);

        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
            st.execute(CURRENT_TENANT_ID_FN);
            // policy 的 TO 子句引用角色，角色必须先存在，否则 CREATE POLICY 直接报 role does not exist
            st.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + APP_ROLE + "') THEN "
                    + "CREATE ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; ELSE "
                    + "ALTER ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; END IF; END $$;");
            st.execute("GRANT CONNECT ON DATABASE " + pg.getDatabaseName() + " TO " + APP_ROLE);
            st.execute("GRANT USAGE ON SCHEMA public TO " + APP_ROLE);
            st.execute("GRANT USAGE ON SCHEMA " + SCHEMA + " TO " + APP_ROLE);
            for (String ddl : productionApprovalDdl()) {
                st.execute(ddl);
            }
            // 生产由 createTenantSchema 统一授权，DDL 文本里只有序列权限，表权限须补上
            st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + SCHEMA
                    + ".tool_approval_request TO " + APP_ROLE);
        }

        appDs = dataSource(APP_ROLE, APP_PASSWORD, 16);
        sessionFactory = buildSessionFactory(appDs);
        pool = Executors.newFixedThreadPool(8);
    }

    @AfterAll
    static void tearDown() {
        if (pool != null) {
            pool.shutdownNow();
        }
        if (appDs != null) {
            appDs.close();
        }
        if (superDs != null) {
            superDs.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    // ---------- 用例 ----------

    /**
     * §7-8 并发 resume 抢占（本 IT 的核心）：8 个线程同时对同一 threadId 的整批单调
     * {@code claimResume}，必须<b>恰好一个</b>抢到。断言三件事，缺一都放行不了「高危工具执行两次」：
     * ① 成功数恰好 1；② 整批单全部 {@code RUNNING}（不存在「部分抢到」的半续跑）；
     * ③ {@code resume_attempts} 只加 1（失败方不得计数，否则重试上限被并发吃光）。
     */
    @Test
    void concurrentClaimResumeLetsExactlyOneCallerThrough() throws Exception {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 3);

        List<Integer> affected = race(8, () -> withTenant(TENANT_A,
                () -> claim(TENANT_A, threadId, MAX_ATTEMPTS)));

        long winners = affected.stream().filter(rows -> rows > 0).count();
        assertEquals(1L, winners, "🔴 并发抢占必须恰好 1 个成功，实际各线程影响行数=" + affected);
        assertEquals(3L, countBy(threadId, "resume_state = 'RUNNING'"),
                "整批 3 张单必须全部进入 RUNNING：部分抢到会造成半续跑（部分工具执行、部分不执行）");
        assertEquals(3L, countBy(threadId, "resume_attempts = 1"),
                "🔴 resume_attempts 只能加 1，失败方计数会让重试上限被并发消耗");
    }

    /**
     * §7-8 幂等落单：同一 {@code (tenant_id, tool_call_id)} 并发插入（续跑失败重试、重复挂起帧的
     * 真实形态），靠唯一索引 + {@code ON CONFLICT DO NOTHING} 必须「零异常、只落一行」。
     * 若退化成普通 insert，重复挂起会把整轮打成失败。
     */
    @Test
    void concurrentInsertIgnoreConflictLandsExactlyOneRow() throws Exception {
        String threadId = newThreadId();
        String toolCallId = "call-idem-" + System.nanoTime();

        List<Integer> inserted = race(8, () -> withTenant(TENANT_A, () -> {
            try (SqlSession session = sessionFactory.openSession(true)) {
                return session.getMapper(ToolApprovalRequestMapper.class)
                        .insertIgnoreConflict(newGraphRequest(TENANT_A, threadId, toolCallId));
            }
        }));

        assertEquals(1L, inserted.stream().filter(rows -> rows == 1).count(),
                "8 路并发插入应恰好 1 路返回 1、其余返回 0，实际=" + inserted);
        assertEquals(1L, countWhere("tool_call_id = '" + toolCallId + "'"),
                "🔴 同一 tool_call_id 只能落一单，否则续跑重建 InterruptionMetadata 会拿到多条决策");
    }

    /**
     * §7-22 后半 + §7-8 的时序面：第一轮抢占成功（RUNNING）后，第二条 resume 必须抢不到（rows=0）。
     * 与并发用例互补——并发用例防「同时」，本条防「先后」：僵尸回收前放行第二条续跑，工具就执行两次。
     */
    @Test
    void secondClaimFailsWhileFirstRoundStillRunning() {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 2);

        int first = withTenant(TENANT_A, () -> claim(TENANT_A, threadId, MAX_ATTEMPTS));
        int second = withTenant(TENANT_A, () -> claim(TENANT_A, threadId, MAX_ATTEMPTS));

        assertEquals(2, first, "第一次应抢到整批 2 张单");
        assertEquals(0, second, "🔴 RUNNING 期间第二次抢占必须为 0 行，否则同一轮工具执行两次");
    }

    /**
     * §7-23 重试上限：{@code resume_attempts} 已达上限时抢占 SQL 必须落空（rows=0），
     * 使前端能提示「续跑多次失败」而不是无限重试。
     */
    @Test
    void claimIsRefusedOnceAttemptsReachCap() {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 1);
        setColumn(threadId, "resume_attempts = " + MAX_ATTEMPTS + ", resume_state = 'FAILED'");

        int rows = withTenant(TENANT_A, () -> claim(TENANT_A, threadId, MAX_ATTEMPTS));

        assertEquals(0, rows, "resume_attempts=" + MAX_ATTEMPTS + " 时不得再放行续跑");
    }

    /**
     * 「续跑次数上限」的计数范围：{@code resume_attempts} 按审批轮次（{@code resume_epoch}）划断，
     * 不是按 threadId 累加。threadId 是会话级键，一次会话里合法地多轮挂起是常态，若跨轮累加，
     * 第 4 轮合法审批会被误判成「重试耗尽」而永久卡死。
     */
    @Test
    void exhaustedHistoryRoundDoesNotBlockNewRound() {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 2);
        setColumn(threadId, "resume_attempts = " + MAX_ATTEMPTS + ", resume_state = 'FAILED'");
        assertEquals(0, withTenant(TENANT_A, () -> claim(TENANT_A, threadId, MAX_ATTEMPTS)),
                "前置条件失效：第 0 轮已达上限，本应抢不到");

        insertGraphBatch(TENANT_A, threadId, 1, 1);

        int newRound = withTenant(TENANT_A, () -> claim(TENANT_A, threadId, MAX_ATTEMPTS, 1));

        assertEquals(1, newRound, "🔴 新一轮（epoch=1）必须能抢占：历史轮次耗尽不得跨轮污染");
        assertEquals(2L, countBy(threadId, "COALESCE(resume_epoch, 0) = 0 AND resume_state = 'FAILED'"),
                "抢占新一轮不得改写历史轮次状态");
        assertEquals(1L, countBy(threadId, "COALESCE(resume_epoch, 0) = 1 AND resume_attempts = 1"),
                "新一轮计数应独立从 1 开始");
    }

    /**
     * 回填按轮划断：新一轮 PENDING 单已被 {@code markResumeDone} 打成 DONE 的话，
     * 该轮永远不满足 {@code resume_state IN ('NONE','FAILED')}，等于审批单静默死锁。
     */
    @Test
    void resumeWriteBackTouchesOnlyItsOwnRound() {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 2);
        insertGraphBatch(TENANT_A, threadId, 1, 1);

        int done = withTenant(TENANT_A, () -> {
            try (SqlSession session = sessionFactory.openSession(true)) {
                return session.getMapper(ToolApprovalRequestMapper.class)
                        .markResumeDone(TENANT_A, threadId, 0);
            }
        });

        assertEquals(2, done, "回填应只影响本轮 2 张单");
        assertEquals(1L, countBy(threadId, "COALESCE(resume_epoch, 0) = 1 AND resume_state = 'NONE'"),
                "🔴 新一轮单必须仍是 NONE，否则新一轮永远抢不到续跑");
    }

    /**
     * §7-5 / §7-15 跨租户红线（RLS <b>行为</b>验证，不是「policy 对象存在」验证）。
     *
     * <p>关键设计：统计 SQL <b>不带任何 tenant_id 条件</b>，只靠连接上的 {@code app.tenant_id}
     * 决定可见性。若沿用 Mapper 的 {@code WHERE tenant_id = #{tenantId}}，返回 0 行既可能是
     * RLS 生效也可能是 WHERE 生效，证明不了红线。同时以租户 A 身份统计作对照，
     * 排除「表本来就是空的」这种假阴性。</p>
     */
    @Test
    void rlsHidesOtherTenantApprovalsFromReadAndClaim() throws Exception {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 2);

        String unfiltered = "thread_id = '" + threadId + "'";
        assertEquals(2L, countViaAppRole(TENANT_A, unfiltered),
                "前置对照失效：租户 A 自己都读不到这 2 行，后续 0 行的断言没有意义");
        assertEquals(0L, countViaAppRole(TENANT_B, unfiltered),
                "🔴 租户 B 能看到租户 A 的审批单：USING 子句未生效（不带 tenant_id 条件仍越界可见）");

        int stolen = withTenant(TENANT_B, () -> claim(TENANT_B, threadId, MAX_ATTEMPTS));
        assertEquals(0, stolen, "🔴 租户 B 抢占了租户 A 的续跑");
        assertEquals(2L, countBy(threadId, "resume_state = 'NONE'"),
                "跨租户抢占不得改写租户 A 的续跑状态");

        assertWithCheckRejectsCrossTenantInsert(threadId);
    }

    /**
     * §7-4 / §7-22 超时收敛的条件更新：已收敛的单不得重复收敛；期间已被批准的单
     * 更不得被超时打回 DENIED（{@code status='PENDING'} 条件是唯一防线，无条件
     * {@code updateById} 会静默否决审批人决策）。
     */
    @Test
    void convergeTimeoutSkipsRowAlreadyDecided() {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 1);
        setColumn(threadId, "status = 'PENDING'");
        long id = singleId(threadId);

        int first = withTenant(TENANT_A, () -> converge(id, "超时自动拒绝"));
        int replay = withTenant(TENANT_A, () -> converge(id, "超时自动拒绝"));

        assertEquals(1, first, "PENDING 单首次收敛应生效");
        assertEquals(0, replay, "🔴 已收敛（DENIED）的单不得被重复收敛");

        setColumn(threadId, "status = 'APPROVED', resume_state = 'NONE'");
        int afterApprove = withTenant(TENANT_A, () -> converge(id, "超时自动拒绝"));
        assertEquals(0, afterApprove, "🔴 已批准的单被超时收敛打回 DENIED，等于静默否决审批人决策");
        assertEquals(1L, countBy(threadId, "status = 'APPROVED'"), "已批准状态必须保持");
    }

    /**
     * §7-22 真库伪造（缺口 G-3）：<b>决策时刻很旧、但续跑刚开始</b>的 {@code RUNNING} 单，
     * 跑完僵尸回收后必须<b>仍是 {@code RUNNING}</b>。
     *
     * <p>这是单元层「SQL 文本不含 {@code decided_at}」那条契约断言替代不了的部分：文本不含列名
     * 只证明没写错，不证明阈值真的按启动时刻生效。此处伪造一行
     * {@code decided_at = now - 10 天} + {@code resume_started_at = now}，若判定基准被换成
     * {@code decided_at}，这行会被立刻打成 {@code FAILED}，前端随即看到可续跑状态放行第二次续跑，
     * <b>高危工具执行两次</b>。
     */
    @Test
    void staleDecidedAtWithFreshResumeStartedAtIsNotReclaimed() {
        String threadId = newThreadId();
        insertGraphBatch(TENANT_A, threadId, 2);
        // 伪造「决策后隔了很久才续跑」：decided_at 远超僵尸阈值，resume_started_at 就在刚刚
        setColumn(threadId, "status = 'APPROVED', resume_state = 'RUNNING', "
                + "decided_at = now() - interval '10 days', "
                + "resume_started_at = now()");
        // 回收 SQL 按租户全量扫描、不带 threadId，故用「回收前既存超时行数」做基线，
        // 把返回行数逐行归因，不受其它用例残留影响
        long staleBefore = staleRunningRows();

        int reclaimed = withTenant(TENANT_A,
                () -> reclaimZombieResume(OffsetDateTime.now().minusMinutes(ZOMBIE_MINUTES)));

        assertEquals((int) staleBefore, reclaimed,
                "🔴 回收行数超出回收前的超时行数，说明把 resume_started_at 新鲜的单也误杀了"
                        + "（按 decided_at 判定僵尸 → 放行第二条续跑 → 高危工具执行两次）");
        assertEquals(2L, countBy(threadId, "resume_state = 'RUNNING'"),
                "🔴 resume_started_at 新鲜的 RUNNING 单必须保持 RUNNING，实际被误杀");
    }

    /**
     * §7-21 真库伪造（缺口 G-3）：{@code resume_started_at} 早于阈值的 {@code RUNNING} 单
     * 必须被打回 {@code FAILED}（否则 {@code resumeReady} 恒 false、该轮审批永久悬挂），
     * 且 {@code resume_attempts} <b>不得</b>递增（本次不是真实续跑尝试，递增会提前吃光重试上限）。
     *
     * <p>同批放一张 {@code resume_started_at} 新鲜的对照单，证明回收打的是「超时的行」而不是
     * 无条件扫全表。
     */
    @Test
    void zombieRunningRowBeyondResumeStartedAtThresholdIsMarkedFailed() {
        String zombieThread = newThreadId();
        String freshThread = newThreadId();
        insertGraphBatch(TENANT_A, zombieThread, 2);
        insertGraphBatch(TENANT_A, freshThread, 1);
        setColumn(zombieThread, "status = 'APPROVED', resume_state = 'RUNNING', "
                + "resume_started_at = now() - interval '10 minutes'");
        setColumn(freshThread, "status = 'APPROVED', resume_state = 'RUNNING', "
                + "resume_started_at = now()");
        long staleBefore = staleRunningRows();
        assertTrue(staleBefore >= 2L,
                "前置失效：伪造的 2 行超时 RUNNING 单没有被判定为超时，阈值口径与实现不一致");

        int reclaimed = withTenant(TENANT_A,
                () -> reclaimZombieResume(OffsetDateTime.now().minusMinutes(ZOMBIE_MINUTES)));

        assertEquals((int) staleBefore, reclaimed,
                "🔴 回收行数必须恰好等于全部超时 RUNNING 行数，实际=" + reclaimed
                        + " 回收前超时行数=" + staleBefore);
        assertEquals(2L, countBy(zombieThread, "resume_state = 'FAILED'"),
                "🔴 超时 RUNNING 单必须被打回 FAILED，否则该轮审批永久悬挂");
        assertEquals(1L, countBy(freshThread, "resume_state = 'RUNNING'"),
                "🔴 未超时的 RUNNING 单不得被连带回收");
        assertEquals(0L, countBy(zombieThread, "COALESCE(resume_attempts, 0) <> 0"),
                "🔴 回收不得递增 resume_attempts，否则重试上限被清理任务吃光");
        // 回收后必须能重新抢占：这是「该轮审批恢复可续跑」的实际含义
        assertEquals(2, withTenant(TENANT_A, () -> claim(TENANT_A, zombieThread, MAX_ATTEMPTS)),
                "🔴 回收后该轮应重新可抢占，否则 FAILED 只是个死状态");
    }

    // ---------- 断言辅助 ----------

    /** WITH CHECK 侧红线：以租户 B 身份写 {@code tenant_id=A} 的行必须被拒。 */
    private static void assertWithCheckRejectsCrossTenantInsert(String threadId) throws SQLException {
        try (Connection app = appDs.getConnection(); Statement st = app.createStatement()) {
            st.execute("SET search_path TO " + SCHEMA + ", public");
            st.execute("SET app.tenant_id = " + TENANT_B);
            SQLException denied = assertThrows(SQLException.class,
                    () -> st.executeUpdate("INSERT INTO tool_approval_request "
                            + "(tenant_id, tool_name, status, approval_mode, resume_state, tool_call_id, thread_id) "
                            + "VALUES (" + TENANT_A + ", 'execute', 'PENDING', 'GRAPH', 'NONE', "
                            + "'cross-" + System.nanoTime() + "', '" + threadId + "')"),
                    "🔴 以租户 B 身份写 tenant_id=A 的行必须被 WITH CHECK 拒绝");
            assertTrue(denied.getMessage() != null
                            && (denied.getMessage().contains("row-level security")
                            || denied.getMessage().contains("policy")),
                    "错误信息应指向 RLS policy，实际：" + denied.getMessage());
        }
    }

    // ---------- Mapper 调用（一律经真 Mapper，不用裸 SQL 代替被测方法） ----------

    private static int claim(long tenantId, String threadId, int maxAttempts) {
        // 造数落的单落在第 0 轮（DDL 默认值即 0，fake 与生产都按 COALESCE(resume_epoch,0) 兜底）
        return claim(tenantId, threadId, maxAttempts, 0);
    }

    private static int claim(long tenantId, String threadId, int maxAttempts, int resumeEpoch) {
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(ToolApprovalRequestMapper.class)
                    .claimResume(tenantId, threadId, OffsetDateTime.now(ZoneOffset.UTC), maxAttempts,
                            resumeEpoch);
        }
    }

    /**
     * 僵尸回收：走真 Mapper（§7-21/§7-22 的判定 SQL 本体）。
     *
     * <p>{@code CheckpointReclaimJob} 只负责「阈值 = now - resumeZombieMinutes」与租户上下文双设
     * （已由 {@code CheckpointReclaimJobTest} 覆盖），真正决定误杀与否的是这条 UPDATE 的 WHERE，
     * 只能在真库上伪造时间戳来验。
     */
    private static int reclaimZombieResume(OffsetDateTime threshold) {
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(ToolApprovalRequestMapper.class)
                    .reclaimZombieResume(TENANT_A, threshold);
        }
    }

    private static int converge(long id, String reason) {
        try (SqlSession session = sessionFactory.openSession(true)) {
            return session.getMapper(ToolApprovalRequestMapper.class)
                    .convergeTimeout(id, TENANT_A, reason, LocalDateTime.now(), "GRAPH");
        }
    }

    /** 一轮挂起落的整批 GRAPH 单：resume_state=NONE，即「等续跑」的真实形态。 */
    private static void insertGraphBatch(long tenantId, String threadId, int size) {
        insertGraphBatch(tenantId, threadId, size, 0);
    }

    /**
     * 同一 threadId 的第 N 轮挂起。tool_call_id 必须按轮次错开——真实场景每轮 toolCallId 天然不同，
     * 若沿用同一批 id 会被唯一索引吃掉，测不出多轮语义。
     */
    private static void insertGraphBatch(long tenantId, String threadId, int size, int resumeEpoch) {
        withTenant(tenantId, () -> {
            try (SqlSession session = sessionFactory.openSession(true)) {
                ToolApprovalRequestMapper mapper = session.getMapper(ToolApprovalRequestMapper.class);
                for (int i = 0; i < size; i++) {
                    mapper.insertIgnoreConflict(newGraphRequest(tenantId, threadId,
                            threadId + "-epoch-" + resumeEpoch + "-call-" + i, resumeEpoch));
                }
            }
            return null;
        });
    }

    private static ToolApprovalRequest newGraphRequest(long tenantId, String threadId, String toolCallId) {
        return newGraphRequest(tenantId, threadId, toolCallId, 0);
    }

    private static ToolApprovalRequest newGraphRequest(long tenantId, String threadId, String toolCallId,
                                                       int resumeEpoch) {
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setTenantId(tenantId);
        req.setToolName("execute");
        req.setArgsJson("{\"command\":\"rm -rf /tmp/x\"}");
        req.setSessionId("sess-" + threadId);
        req.setRequesterUserId(REQUESTER_USER);
        req.setStatus("APPROVED");
        req.setRequestedAt(LocalDateTime.now());
        req.setToolCallId(toolCallId);
        req.setThreadId(threadId);
        req.setApprovalMode("GRAPH");
        req.setResumeState("NONE");
        req.setResumeAttempts(0);
        req.setResumeEpoch(resumeEpoch);
        req.setQueryText("帮我清理临时目录");
        return req;
    }

    /**
     * 租户上下文铺法与生产一致：{@code TenantContext} 是纯 ThreadLocal，
     * {@code TenantSchemaInterceptor} 每条 SQL 前读它来 {@code SET search_path} 与 {@code app.tenant_id}。
     */
    private static <T> T withTenant(long tenantId, CallableWithException<T> body) {
        TenantContext.setTenantId(tenantId);
        TenantContext.setSchema(SCHEMA);
        TenantContext.setUserId(REQUESTER_USER);
        try {
            return body.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            TenantContext.clear();
        }
    }

    /** 让 n 个任务在同一道栅栏后同时发车，制造真实并发窗口。 */
    private static <T> List<T> race(int n, CallableWithException<T> task) throws Exception {
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                return task.call();
            }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS), "并发任务未能全部就位");
        go.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get(30, TimeUnit.SECONDS));
        }
        return results;
    }

    // ---------- 直连 SQL（造数与断言用） ----------

    /** 以应用身份统计：这是唯一能证明 RLS 生效的读法（superuser 会绕过 RLS）。 */
    private static long countViaAppRole(long tenantId, String where) throws SQLException {
        try (Connection app = appDs.getConnection();
             Statement st = app.createStatement()) {
            st.execute("SET search_path TO " + SCHEMA + ", public");
            st.execute("SET app.tenant_id = " + tenantId);
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM tool_approval_request WHERE " + where)) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static long countBy(String threadId, String extraWhere) {        try {
            return countWhere("thread_id = '" + threadId + "' AND " + extraWhere);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long countWhere(String where) throws SQLException {
        return count("SELECT COUNT(*) FROM " + SCHEMA + ".tool_approval_request WHERE " + where);
    }

    /**
     * 全表（本 schema、租户 A）内「{@code resume_started_at} 早于阈值」的 GRAPH {@code RUNNING} 行数。
     *
     * <p>僵尸回收按租户全量扫描、不限 threadId，故必须用它把「本次回收的行数」逐行归因到本用例。
     */
    private static long staleRunningRows() {
        try {
            return countWhere("tenant_id = " + TENANT_A
                    + " AND approval_mode = 'GRAPH' AND resume_state = 'RUNNING'"
                    + " AND resume_started_at < now() - make_interval(mins => " + ZOMBIE_MINUTES + ")");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long count(String sql) throws SQLException {
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long singleId(String threadId) {
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id FROM " + SCHEMA + ".tool_approval_request WHERE thread_id = ?")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void setColumn(String threadId, String assignments) {
        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE " + SCHEMA + ".tool_approval_request SET " + assignments
                    + " WHERE thread_id = '" + threadId + "'");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String newThreadId() {
        return "ag:" + TENANT_A + ":" + UUID.randomUUID();
    }

    // ---------- 装配 ----------

    private static HikariDataSource dataSource(String user, String password, int maxPool) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(pg.getJdbcUrl());
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(maxPool);
        return new HikariDataSource(cfg);
    }

    /** 装配范式对齐 workflow 侧 IT：真 {@link TenantSchemaInterceptor}，不加载 Spring 上下文。 */
    private static SqlSessionFactory buildSessionFactory(DataSource dataSource) throws Exception {
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantSchemaInterceptor());
        factory.setPlugins(interceptor);
        SqlSessionFactory created = factory.getObject();
        assertNotNull(created);
        created.getConfiguration().setMapUnderscoreToCamelCase(true);
        created.getConfiguration().addMapper(ToolApprovalRequestMapper.class);
        return created;
    }

    /**
     * 从生产 DDL 文本切出审批单相关语句。{@code buildCreateTableSql} 是纯字符串组装，
     * 反射只为拿到这两个包私有方法（构造器依赖传 null 即可，方法体不触碰它们）。
     */
    private static List<String> productionApprovalDdl() throws Exception {
        Constructor<?> ctor = TenantServiceImpl.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        Object service = ctor.newInstance(new Object[ctor.getParameterCount()]);
        StringBuilder all = new StringBuilder();
        for (String methodName : List.of("buildCreateTableSql", "buildCreateIndexSql")) {
            Method method = TenantServiceImpl.class.getDeclaredMethod(methodName, String.class);
            method.setAccessible(true);
            all.append((String) method.invoke(service, SCHEMA)).append('\n');
        }
        List<String> statements = new ArrayList<>();
        for (String raw : all.toString().split(";")) {
            String statement = raw.trim();
            if (!statement.isEmpty() && statement.contains("tool_approval_request")) {
                statements.add(statement);
            }
        }
        assertTrue(statements.stream().anyMatch(s -> s.toUpperCase().startsWith("CREATE TABLE")),
                "未能从生产 DDL 中切出审批单建表语句，本 IT 的前置已失效");
        return statements;
    }

    /** 允许抛受检异常的并发任务体。 */
    @FunctionalInterface
    private interface CallableWithException<T> {
        T call() throws Exception;
    }
}
