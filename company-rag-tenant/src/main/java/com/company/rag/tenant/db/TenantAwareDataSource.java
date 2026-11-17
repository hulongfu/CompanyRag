package com.company.rag.tenant.db;

import com.company.rag.tenant.context.TenantContext;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import java.sql.Connection;
import java.sql.Statement;

/**
 * 包装既有 Hikari DataSource：getConnection() 按 TenantContext 设 search_path + app.tenant_id。
 * 与 TenantSchemaInterceptor（MyBatis 层）完全同构的安全模型；空 schema 或空 tenantId 时 fail-fast（V3/R1 红线）。
 *
 * <p>本类自 company-rag-workflow 的 engine 包下沉而来：只依赖 {@link TenantContext}、
 * 不依赖 graph-core，是纯多租户数据源基础设施，agent 侧 checkpoint saver 与 workflow 侧图执行都要复用。</p>
 *
 * <p>修正（实码确认）：
 * <ul>
 *   <li>{@code DelegatingDataSource} 没有 {@code DelegatingDataSource(DataSource)} 构造器，
 *       故构造器内 {@code super(); setTargetDataSource(delegate);}，getConnection 调 {@code super.getConnection()}。</li>
 *   <li>schema 名来自 {@code TenantContext.getSchema()}（真实 schema 名，如 tenant_hufu_tenant），非 "tenant_"+tenantId。</li>
 *   <li>SET 语句写法与 TenantSchemaInterceptor.java:96,98 完全一致；app.tenant_id 为数值，不加引号。</li>
 * </ul>
 */
public class TenantAwareDataSource extends DelegatingDataSource {

    public TenantAwareDataSource(javax.sql.DataSource delegate) {
        super();
        setTargetDataSource(delegate);
    }

    @Override
    public Connection getConnection() throws java.sql.SQLException {
        String schema = TenantContext.getSchema();
        Long tenantId = TenantContext.getTenantId();
        // 安全红线：缺 schema 或 tenantId 时 fail-fast，杜绝漏带租户导致跨 schema 串写
        if (schema == null || schema.isBlank() || tenantId == null) {
            throw new IllegalStateException(
                    "tenant schema/tenantId required for workflow checkpoint (TenantAwareDataSource): schema="
                            + schema + ", tenantId=" + tenantId);
        }
        // 校验 schema 名称，防止 SQL 注入（与 TenantSchemaInterceptor 一致）
        if (!schema.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
            throw new IllegalStateException("非法 Schema 名称：" + schema);
        }
        Connection c = super.getConnection();
        try (Statement st = c.createStatement()) {
            // 注意：app.tenant_id 是数值，不加引号（与 TenantSchemaInterceptor.java:98 完全一致）
            st.execute("SET search_path TO " + schema + ", public");
            st.execute("SET app.tenant_id = " + tenantId);
        }
        return c;
    }
}