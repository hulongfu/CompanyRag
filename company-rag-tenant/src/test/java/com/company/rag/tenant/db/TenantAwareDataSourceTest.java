package com.company.rag.tenant.db;

import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantAwareDataSourceTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    /** 空租户（无 schema/tenantId）必须 fail-fast，绝不调用底层连接 */
    @Test
    void empty_tenant_fail_fast() throws Exception {
        javax.sql.DataSource delegate = mock(javax.sql.DataSource.class);
        TenantAwareDataSource ds = new TenantAwareDataSource(delegate);
        TenantContext.clear();
        assertThrows(IllegalStateException.class, ds::getConnection);
        // 底层连接绝不应被取出
        verify(delegate, never()).getConnection();
    }

    /** 有租户上下文时，必须在连接上设置 search_path + 数值型 app.tenant_id（与 TenantSchemaInterceptor 同构） */
    @Test
    void sets_search_path_and_numeric_tenant_id() throws Exception {
        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);

        javax.sql.DataSource delegate = mock(javax.sql.DataSource.class);
        when(delegate.getConnection()).thenReturn(conn);

        TenantContext.setSchema("tenant_hufu_tenant");
        TenantContext.setTenantId(123L);

        TenantAwareDataSource ds = new TenantAwareDataSource(delegate);
        Connection got = ds.getConnection();
        assertSame(conn, got);

        // 校验两条 SET 语句：search_path 含真实 schema，app.tenant_id 为数值（不加引号）
        verify(st).execute("SET search_path TO tenant_hufu_tenant, public");
        verify(st).execute("SET app.tenant_id = 123");
    }

    /** 非法 schema 名必须拒绝，防 SQL 注入（不得走到底层连接） */
    @Test
    void illegal_schema_name_rejected() throws Exception {
        javax.sql.DataSource delegate = mock(javax.sql.DataSource.class);
        TenantAwareDataSource ds = new TenantAwareDataSource(delegate);
        TenantContext.setSchema("tenant_a; DROP TABLE x");
        TenantContext.setTenantId(1L);

        assertThrows(IllegalStateException.class, ds::getConnection);
        verify(delegate, never()).getConnection();
    }
}