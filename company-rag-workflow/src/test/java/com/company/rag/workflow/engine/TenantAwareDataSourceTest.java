package com.company.rag.workflow.engine;

import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 守护 workflow 侧的 {@link TenantAwareDataSource} 过渡壳：它必须是 tenant 模块新类的子类，
 * 且行为完全继承（不重复实现）。新代码应直接用 {@code com.company.rag.tenant.db.TenantAwareDataSource}。
 */
class TenantAwareDataSourceTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void isSubclassOfTenantModuleDataSource() {
        assertTrue(com.company.rag.tenant.db.TenantAwareDataSource.class
                .isAssignableFrom(TenantAwareDataSource.class));
    }

    /** 空租户必须 fail-fast，绝不调用底层连接（行为继承自 tenant 模块新类） */
    @Test
    void empty_tenant_fail_fast() throws Exception {
        javax.sql.DataSource delegate = mock(javax.sql.DataSource.class);
        TenantAwareDataSource ds = new TenantAwareDataSource(delegate);
        TenantContext.clear();
        assertThrows(IllegalStateException.class, ds::getConnection);
        verify(delegate, never()).getConnection();
    }
}