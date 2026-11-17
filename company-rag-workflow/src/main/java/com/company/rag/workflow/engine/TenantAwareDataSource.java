package com.company.rag.workflow.engine;

/**
 * @deprecated 已下沉至 {@link com.company.rag.tenant.db.TenantAwareDataSource}（只依赖 TenantContext、
 *     不依赖 graph-core，agent 侧 checkpoint saver 与 workflow 侧图执行共用）。
 *
 *     <p>本类仅作过渡壳保留：逻辑全部继承自新类，无任何重复实现。workflow 模块内已全部改用
 *     {@code com.company.rag.tenant.db.TenantAwareDataSource}，新代码请勿再引用本类。</p>
 */
@Deprecated
public class TenantAwareDataSource extends com.company.rag.tenant.db.TenantAwareDataSource {

    public TenantAwareDataSource(javax.sql.DataSource delegate) {
        super(delegate);
    }
}