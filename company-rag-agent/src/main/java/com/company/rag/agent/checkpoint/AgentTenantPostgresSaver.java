package com.company.rag.agent.checkpoint;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.common.constant.WorkflowDdl;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.tenant.db.TenantAwareDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * agent 侧带租户路由的 checkpoint 存储。
 *
 * <p>与 workflow 侧 {@code TenantAwarePostgresSaver} 同构，但<b>多一层上下文恢复</b>：
 * checkpoint 的读写由框架内部调度线程触发，那些线程上没有请求线程的 {@code TenantContext}，
 * 而 {@link TenantAwareDataSource#getConnection()} 缺上下文即 fail-fast。因此必须在每个
 * 真正发起 DB I/O 的钩子里，先从 {@link RunnableConfig} 的 metadata 取回租户快照并
 * {@link TenantContextSnapshot#apply()}，完成后 {@link TenantContextSnapshot#clear()}。
 *
 * <p>为什么覆写 4 个 {@code protected} 钩子而不是 {@code put/get/list/release}：
 * 后者在 {@code MemorySaver} 中声明为 {@code public final}，编译期不可覆写；4 个钩子均接收
 * {@link RunnableConfig} 且都先于 {@code getConnection()} 执行，是唯一可行的注入点。
 * 四个钩子必须全部包裹，漏一个就会在对应路径 fail-fast。
 *
 * <p>为什么不与 workflow 共用：本类依赖 graph-core，下沉 tenant 模块会把 spring-ai/graph
 * 全家桶拉进「多租户基础设施」，破坏模块边界。
 */
public class AgentTenantPostgresSaver extends PostgresSaver {

    /** 构造期间临时持有数据源：父类构造会立即调 getConnection()，早于实例字段赋值。 */
    private static final ThreadLocal<TenantAwareDataSource> CONSTRUCTING_DS = new ThreadLocal<>();

    private final TenantAwareDataSource tenantDs;

    /** 已建表的租户，避免每次请求重复 DDL。 */
    private final ConcurrentHashMap.KeySetView<Long, Boolean> ensuredTenants = ConcurrentHashMap.newKeySet();

    /**
     * 静态工厂：在 {@code super(builder)} 之前把数据源放进线程局部，供父类构造期的
     * {@code getConnection()} 取用。
     *
     * @param builder  已配置好序列化器、且 {@code createTables(false)} 的构造器
     * @param tenantDs 租户感知数据源
     * @return saver 实例
     * @throws SQLException 建表等初始化失败
     */
    public static AgentTenantPostgresSaver create(PostgresSaver.Builder builder, TenantAwareDataSource tenantDs)
            throws SQLException {
        CONSTRUCTING_DS.set(tenantDs);
        try {
            return new AgentTenantPostgresSaver(builder, tenantDs);
        } finally {
            CONSTRUCTING_DS.remove();
        }
    }

    private AgentTenantPostgresSaver(PostgresSaver.Builder builder, TenantAwareDataSource tenantDs)
            throws SQLException {
        super(builder);
        this.tenantDs = tenantDs;
    }

    @Override
    protected Connection getConnection() throws SQLException {
        TenantAwareDataSource ds = this.tenantDs != null ? this.tenantDs : CONSTRUCTING_DS.get();
        if (ds == null) {
            throw new IllegalStateException("TenantAwareDataSource 未就绪（AgentTenantPostgresSaver）");
        }
        return ds.getConnection();
    }

    @Override
    protected LinkedList<Checkpoint> loadedCheckpoints(RunnableConfig config, LinkedList<Checkpoint> checkpoints)
            throws Exception {
        TenantContextSnapshot snapshot = applySnapshotFrom(config);
        try {
            return super.loadedCheckpoints(config, checkpoints);
        } finally {
            clearSnapshot(snapshot);
        }
    }

    @Override
    protected void insertedCheckpoint(RunnableConfig config, LinkedList<Checkpoint> checkpoints, Checkpoint checkpoint)
            throws Exception {
        TenantContextSnapshot snapshot = applySnapshotFrom(config);
        try {
            super.insertedCheckpoint(config, checkpoints, checkpoint);
        } finally {
            clearSnapshot(snapshot);
        }
    }

    @Override
    protected void updatedCheckpoint(RunnableConfig config, LinkedList<Checkpoint> checkpoints, Checkpoint checkpoint)
            throws Exception {
        TenantContextSnapshot snapshot = applySnapshotFrom(config);
        try {
            super.updatedCheckpoint(config, checkpoints, checkpoint);
        } finally {
            clearSnapshot(snapshot);
        }
    }

    @Override
    protected void releasedCheckpoints(RunnableConfig config, LinkedList<Checkpoint> checkpoints,
                                       BaseCheckpointSaver.Tag tag) throws Exception {
        TenantContextSnapshot snapshot = applySnapshotFrom(config);
        try {
            super.releasedCheckpoints(config, checkpoints, tag);
        } finally {
            clearSnapshot(snapshot);
        }
    }

    /**
     * 从 config metadata 还原租户快照并写回当前线程。
     *
     * <p>取不到快照时<b>不兜底</b>：调度线程上残留的上下文可能属于别的租户，
     * 直接让 {@link TenantAwareDataSource} 在 getConnection 处 fail-fast 更安全。
     *
     * <p>只接受 {@link TenantContextSnapshot} <b>对象</b>：两个生产端
     * （{@code StreamingAgentExecutor.configWithTenantSnapshot} 与
     * {@code AgentApprovalResumeService.buildConfig}）放入的都是对象，工具侧
     * （{@code AggregatedToolCallbackProvider.tenantSnapshotOf}）也按对象取用。
     * 若放宽为接受 Map，同一份 metadata 会出现两套互不兼容的约定。
     *
     * @return 已 apply 的快照，供 finally 精确清理
     */
    private TenantContextSnapshot applySnapshotFrom(RunnableConfig config) {
        Map<String, Object> metadata = config == null ? null : config.metadata().orElse(null);
        Object raw = metadata == null ? null : metadata.get(TenantContextSnapshot.METADATA_KEY);
        TenantContextSnapshot snapshot = raw instanceof TenantContextSnapshot value ? value : null;
        if (snapshot == null) {
            throw new IllegalStateException(
                    "checkpoint 读写缺少租户上下文快照（metadata." + TenantContextSnapshot.METADATA_KEY + "），拒绝落库");
        }
        snapshot.apply();
        return snapshot;
    }

    private static void clearSnapshot(TenantContextSnapshot snapshot) {
        if (snapshot != null) {
            snapshot.clear();
        } else {
            TenantContext.clear();
        }
    }

    /**
     * 覆写框架建表：只执行本项目 checkpoint DDL，绝不执行框架内置那份。
     *
     * <p>原因与 workflow 侧 {@code TenantAwarePostgresSaver#initTable} 完全一致
     * （runbook 6.1 第 12 条）：框架那份索引 DDL 无 {@code IF NOT EXISTS} 且索引名无 schema 前缀，
     * 既会在同一张表上叠出两套索引，又会在每次进程重启时刷
     * {@code relation "idx_lg4jcheckpoint_thread_id" already exists}。</p>
     *
     * <p>本方法由父类构造器触发（虚分派到本覆写），因此执行时线程上必须已持有
     * {@code TenantContext}——{@code AgentFactory.createTenantSaver} 已保证这一点。</p>
     */
    @Override
    protected void initTable(boolean dropTablesFirst, boolean createTables) throws SQLException {
        if (!dropTablesFirst && !createTables) {
            return;
        }
        String schema = TenantAwareDataSource.requireValidSchema(TenantContext.getSchema());
        try (Connection c = getConnection(); java.sql.Statement st = c.createStatement()) {
            if (dropTablesFirst) {
                st.execute(WorkflowDdl.buildCheckpointDrop(schema));
            }
            if (createTables) {
                st.execute(WorkflowDdl.buildCheckpoint(schema));
            }
        }
    }

    /**
     * 在当前租户 schema 内建 checkpoint 表。
     *
     * <p>建表语句来自 {@link WorkflowDdl#buildCheckpoint}（见 {@link #initTable}），
     * 全部对象带 {@code IF NOT EXISTS}，重启与多实例并发重放均安全。
     *
     * <p>并发建表的 42P07 与「表已由迁移脚本以 superuser 预建、应用无 schema CREATE 权限」的
     * 42501 都必须忽略，否则每个租户首次落 checkpoint 就会失败。
     *
     * @param dropFirst 是否先删表（仅测试用）
     * @throws Exception 非幂等类错误
     */
    public void ensureTablesForCurrentTenant(boolean dropFirst) throws Exception {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId != null && ensuredTenants.add(tenantId)) {
            try {
                initTable(dropFirst, true);
            } catch (SQLException e) {
                if (!isAlreadyExists(e) && !"42501".equals(e.getSQLState())) {
                    ensuredTenants.remove(tenantId);
                    throw e;
                }
            }
        }
    }

    private static boolean isAlreadyExists(SQLException e) {
        return "42P07".equals(e.getSQLState())
                || (e.getMessage() != null && e.getMessage().contains("already exists"));
    }
}