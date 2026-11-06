package com.company.rag.tenant.interceptor;

import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import com.company.rag.tenant.context.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;

/**
 * MyBatis-Plus 内拦截器 - 在每条 SQL 执行前设置租户上下文。
 * <p>
 * <strong>多租户隔离架构说明：</strong>
 * <ol>
 *   <li><strong>主隔离（Schema 隔离）</strong>：通过 {@code SET search_path} 路由到租户专属 schema，
 *       这是物理隔离，100% 可靠。每个租户有独立的 schema（如 {@code tenant_companyA}），
 *       数据天然隔离，不会跨租户。</li>
 *   <li><strong>辅助隔离（RLS 行级安全）</strong>：通过 {@code SET app.tenant_id} + RLS 策略提供
 *       深度防御（Defense in Depth）。即使应用层出现 bug 导致 search_path 错误，RLS 仍能提供
 *       额外保护。注意：RLS 是"锦上添花"，不是"雪中送炭"。</li>
 * </ol>
 * <p>
 * <strong>实现细节：</strong>
 * <ul>
 *   <li>使用 {@code SET}（非 {@code SET LOCAL}）：因为 Schema 隔离不依赖事务，每次查询前设置立即可用</li>
 *   <li>安全机制：每条 SQL 执行前都会重新设置租户上下文，确保即使连接池复用也不会残留其他租户的 schema</li>
 *   <li>双模式设计：
 *     <ul>
 *       <li>租户上下文已设置：设置租户专属 schema，允许访问租户表和系统表</li>
 *       <li>租户上下文未设置（如登录）：设置 search_path TO public，只能访问系统表，无法访问租户表</li>
 *     </ul>
 *   </li>
 *   <li>100% 覆盖：所有 MyBatis 查询/更新都会经过此拦截器，确保租户上下文正确设置</li>
 * </ul>
 * <p>
 * <strong>安全边界：</strong>
 * <ul>
 *   <li>✅ Schema 隔离：绝对可靠，物理隔离保证</li>
 *   <li>⚠️ RLS 隔离：最佳努力（best-effort），作为深度防御的补充</li>
 * </ul>
 * 
 * @implNote 关于连接池会话状态清理的说明：
 * <p>
 * 本拦截器不依赖 HikariCP 在连接归还时重置会话状态（HikariCP 默认不做此操作）。
 * 安全性由"每条 SQL 执行前重设租户上下文"保证，这是更可靠的防御策略。
 */
@Slf4j
public class TenantSchemaInterceptor implements InnerInterceptor {

    /**
     * 系统模式 Mapper 白名单：只有这几个 Mapper 允许在<strong>租户上下文缺失</strong>时走 {@code public} schema。
     * <p>
     * 删掉任一项都会打死对应链路，三者都真实依赖"无上下文"运行：
     * <ul>
     *   <li>{@code UserMapper} / {@code TenantMapper} / {@code UserTenantRelMapper}：登录与 JWT 解析阶段
     *       还没有租户上下文（{@code JwtAuthenticationFilter} 需要用 sys_tenant 反查 schema 才能建立上下文）</li>
     *   <li>{@code AuditLogMapper}：审计由后台线程异步写入（{@code AuditLogAsyncWriter}），该线程不继承请求线程的上下文</li>
     * </ul>
     * 匹配方式：取 {@code MappedStatement#getId()} 最后一个 {@code '.'} 之前的部分。这等于 Mapper 接口 FQN
     * <strong>仅在 namespace 就是接口 FQN 时成立</strong>；若将来有人把 XML namespace 写成别的名字，
     * 失配方向是白名单不命中 → 抛异常（fail-closed 侧），不会误放行。
     */
    private static final Set<String> SYSTEM_MODE_MAPPERS = Set.of(
            "com.company.rag.tenant.mapper.UserMapper",
            "com.company.rag.tenant.mapper.TenantMapper",
            "com.company.rag.tenant.mapper.UserTenantRelMapper",
            "com.company.rag.tenant.mapper.AuditLogMapper");

    @Override
    public void beforeQuery(Executor executor, MappedStatement ms, Object parameter,
                            RowBounds rowBounds, ResultHandler resultHandler, BoundSql boundSql) {
        applyTenantContext(executor, ms);
    }

    @Override
    public void beforeUpdate(Executor executor, MappedStatement ms, Object parameter) {
        applyTenantContext(executor, ms);
    }

    /**
     * 在执行连接上设置租户上下文。
     *
     * @param executor MyBatis 执行器
     * @param ms       当前语句，用于在租户上下文缺失时判定是否为系统模式 Mapper
     */
    private void applyTenantContext(Executor executor, MappedStatement ms) {
        String schema = TenantContext.getSchema();
        Long tenantId = TenantContext.getTenantId();
        
        Connection connection;
        try {
            connection = executor.getTransaction().getConnection();
        } catch (SQLException e) {
            // 【安全关键】连接获取失败必须抛异常，不能在未知连接上执行 SQL
            throw new IllegalStateException("获取数据库连接失败，无法设置租户上下文", e);
        }
        
        if (connection == null) {
            return;
        }
        
        try (Statement stmt = connection.createStatement()) {
            // 场景 1：租户上下文已设置 → 设置租户专属 schema
            if (schema != null && !schema.isBlank() && tenantId != null) {
                // 校验 schema 名称，防止 SQL 注入
                if (!schema.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
                    throw new IllegalStateException("非法 Schema 名称：" + schema);
                }
                // 设置 search_path：主隔离（Schema 隔离），100% 可靠
                stmt.execute("SET search_path TO " + schema + ", public");
                // 设置 app.tenant_id：辅助隔离（RLS），深度防御
                stmt.execute("SET app.tenant_id = " + tenantId);
                log.trace("设置租户上下文：schema={}, tenantId={}", schema, tenantId);
                
            } else if (isSystemModeMapper(ms)) {
                // 场景 2：租户上下文未设置，且是系统模式 Mapper（登录认证、后台审计写入等）
                // → 只放开 public schema，无法访问任何租户专属表。
                // app.tenant_id = 0 的既有约束：public.audit_log 只有 GRANT（sql/init.sql），
                // 全仓没有为 public 表建 CREATE POLICY，因此不会被 RLS 按 tenant_id=0 过滤掉；
                // 若将来给 public 表加 RLS，必须复查这个 0 常量是否仍能命中策略。
                stmt.execute("SET search_path TO public");
                stmt.execute("SET app.tenant_id = 0");
                log.trace("未设置租户上下文，系统模式 Mapper 使用 public schema：{}", ms.getId());
            } else {
                // 场景 3：租户上下文缺失 + 非系统模式 Mapper → 拒绝执行。
                // 原先这里静默落到 public，等于用"表不存在"这种含糊的 SQL 错误掩盖上下文丢失，
                // 一旦租户表恰好在 public 也有同名片段就会读错数据；直接抛异常把问题暴露在调用栈上。
                throw new IllegalStateException("租户上下文缺失且非系统模式 Mapper，拒绝执行 SQL：" + ms.getId());
            }
        } catch (SQLException e) {
            // 【安全关键】设置失败必须抛异常，不能在不安全的连接上执行 SQL
            throw new IllegalStateException("设置租户上下文失败：" + e.getMessage(), e);
        }
    }

    /** 判断语句是否属于系统模式 Mapper（允许在无租户上下文时访问 public schema）。 */
    private boolean isSystemModeMapper(MappedStatement ms) {
        String id = ms.getId();
        int lastDot = id.lastIndexOf('.');
        if (lastDot <= 0) {
            return false;
        }
        return SYSTEM_MODE_MAPPERS.contains(id.substring(0, lastDot));
    }
}
