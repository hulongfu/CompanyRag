package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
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
     * 在当前租户 schema 内建 checkpoint 表。
     * <p>⚠️ 参数顺序（对 1.1.2.0 反编译实证）：{@code initTable(dropTablesFirst, createTables)}——
     * 第一个参数是 drop、第二个才是 create。早期误写为 {@code initTable(true, dropFirst)}（只 DROP 不 CREATE），
     * 导致 graphthread 表从未建出（relation does not exist）；已由集成测试抓出并修正。</p>
     * 多实例并发 CREATE TABLE 已在框架 DDL（IF NOT EXISTS）幂等基础上，由调用方 try/catch
     * SQLState=42P07 容错。按租户去重，重复调用直接跳过。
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
                // 多实例并发 CREATE TABLE：已存在即忽略（SQLState 42P07）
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
