package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.company.rag.common.constant.WorkflowDdl;
import com.company.rag.tenant.db.TenantAwareDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 继承原生 PostgresSaver，仅覆写 getConnection() 注入租户路由（R1 修复）。
 * 内部 PGSimpleDataSource 字段因覆写而惰性无效。
 *
 * <p>构造约束（R1·惰性构造）：PostgresSaver(Builder) 无条件调 initTable -> getConnection，
 * 故本类构造只能在“已有 TenantContext”的线程进行（首个 start 时，见 WorkflowGraphRegistry）。
 * 构造器直接使用受保护的 {@code super(builder)}（不调 {@code builder.build()}，后者会现造
 * PGSimpleDataSource 并忽略外部 DataSource）。</p>
 *
 * <p>构造期桥接：Java 要求 {@code super(b)} 必须是构造器首语句，无法在其前赋值实例字段；而父类构造会
 * 立即调用 {@code getConnection()}（经覆写）。为保证构造期内 {@code getConnection()} 能取到
 * TenantAwareDataSource，通过静态工厂 {@link #create} 在 new 之前把 TenantAwareDataSource 放入线程局部，
 * 构造结束后改用实例字段 tenantDs。</p>
 */
public class TenantAwarePostgresSaver extends PostgresSaver {

    /** 构造期间临时持有 TenantAwareDataSource，避免 super() 先于字段赋值导致 NPE */
    private static final ThreadLocal<TenantAwareDataSource> CONSTRUCTING_DS = new ThreadLocal<>();

    private final TenantAwareDataSource tenantDs;

    /** 已为哪些租户建过 checkpoint 表（去重，避免每请求建表）；按 graphId 单例隔离 */
    private final ConcurrentHashMap.KeySetView<Long, Boolean> ensuredTenants =
            ConcurrentHashMap.newKeySet();

    /**
     * 静态工厂：在构造前把 TenantAwareDataSource 放入线程局部，供父类构造调用 getConnection() 时取用。
     */
    public static TenantAwarePostgresSaver create(PostgresSaver.Builder b, TenantAwareDataSource tenantDs)
            throws SQLException {
        CONSTRUCTING_DS.set(tenantDs);
        try {
            return new TenantAwarePostgresSaver(b, tenantDs);
        } finally {
            CONSTRUCTING_DS.remove();
        }
    }

    private TenantAwarePostgresSaver(PostgresSaver.Builder b, TenantAwareDataSource tenantDs) throws SQLException {
        super(b);
        this.tenantDs = tenantDs;
    }

    @Override
    protected Connection getConnection() throws SQLException {
        TenantAwareDataSource ds = this.tenantDs != null ? this.tenantDs : CONSTRUCTING_DS.get();
        if (ds == null) {
            throw new IllegalStateException("TenantAwareDataSource 未就绪（TenantAwarePostgresSaver）");
        }
        return ds.getConnection();   // 全部 DB I/O 经此 -> 落当前租户 schema
    }

    /**
     * 覆写框架建表：只执行本项目 checkpoint DDL，绝不执行框架内置那份。
     *
     * <p><b>为什么必须覆写</b>（runbook 6.1 第 12 条）：框架 {@code PostgresSaver.initTable} 的
     * create 批次里，三条索引是 {@code CREATE INDEX idx_lg4jcheckpoint_thread_id ...}——
     * 既没有 {@code IF NOT EXISTS}，索引名也没有 schema 前缀。后果有两个，且互相放大：
     * <ol>
     *   <li>索引名是 <em>schema 内</em>唯一。框架的无前缀名与 {@link WorkflowDdl} 的
     *       {@code idx_<schema>_...} 前缀名互不冲突，于是同一张 checkpoint 表上堆出两套索引，
     *       每次写 checkpoint 都要维护双份（写放大 + 占用）。</li>
     *   <li>没有 {@code IF NOT EXISTS} → 第二次执行必抛
     *       {@code ERROR: relation "idx_lg4jcheckpoint_thread_id" already exists}。
     *       {@code ensuredTenants} 只在单进程内去重，重启后是空的，所以每次进程重启都会刷一遍
     *       该异常；多实例部署下第二个实例启动也会撞上。</li>
     * </ol>
     *
     * <p>改用 {@link WorkflowDdl#buildCheckpoint} 后，saver 与 superuser 预建通道共用同一份
     * 索引名（前缀 + {@code IF NOT EXISTS}），两条通道互为幂等重放，不再互相踩。</p>
     *
     * <p>{@code dropTablesFirst} 仅供测试重建使用：DROP 会连带删掉该租户的全部在途审批
     * checkpoint，生产路径恒为 false。</p>
     */
    @Override
    protected void initTable(boolean dropTablesFirst, boolean createTables) throws SQLException {
        if (!dropTablesFirst && !createTables) {
            return;
        }
        String schema = TenantAwareDataSource.requireValidSchema(
                com.company.rag.tenant.context.TenantContext.getSchema());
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
     * 全部对象带 {@code IF NOT EXISTS}，因此重启/多实例并发重放是安全的。</p>
     *
     * <p><b>42501（权限不足）同样必须忽略</b>：checkpoint 表由迁移脚本以 superuser 预建
     * （见 {@code WorkflowDdl}），而 {@code CREATE TABLE IF NOT EXISTS} 即使表已存在，
     * PG 仍会先做 schema 的 CREATE 权限校验——应用身份对租户 schema 只有 USAGE，必然抛 42501。
     * 若不吞掉，每个租户首次 start 都会失败。表真缺失时错误会在后续 saver 读写时以
     * relation does not exist 暴露，不会静默。</p>
     */
    public void ensureTablesForCurrentTenant(boolean dropFirst) throws Exception {
        Long tid = com.company.rag.tenant.context.TenantContext.getTenantId();
        if (tid != null && ensuredTenants.add(tid)) {
            try {
                initTable(dropFirst, true);   // (dropFirst, createTables=true)
            } catch (SQLException e) {
                // 多实例并发 CREATE TABLE/INDEX：已存在即忽略（SQLState 42P07）
                // 表已由 superuser 预建：无 schema CREATE 权限即忽略（SQLState 42501）
                if (!isAlreadyExists(e) && !"42501".equals(e.getSQLState())) {
                    ensuredTenants.remove(tid); // 允许重试
                    throw e;
                }
            }
        }
    }

    private static boolean isAlreadyExists(SQLException e) {
        return "42P07".equals(e.getSQLState()) || containsAlreadyExists(e.getMessage());
    }

    private static boolean containsAlreadyExists(String msg) {
        return msg != null && (msg.contains("already exists") || msg.contains("已存在"));
    }
}
