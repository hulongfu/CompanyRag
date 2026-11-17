package com.company.rag.tenant.context;

import com.company.rag.tenant.context.TenantContext;
import org.slf4j.MDC;

/**
 * 租户上下文快照 - 用于跨线程传播租户上下文与日志链路（trace）上下文。
 *
 * <p>TenantContext 与日志 MDC 均基于 ThreadLocal，工作线程无法直接读取请求线程的上下文。
 * 通过本类在请求线程捕获一次快照，随后在 worker 线程执行前调用 {@link #apply()} 写回，
 * finally 中调用 {@link #clear()} 清理，避免线程池复用导致上下文串扰。</p>
 *
 * <p>本类自 company-rag-rag 的 workflow 包下沉而来，供 rag 与 document 模块共用，
 * 解决 document pipeline 需要跨线程恢复租户上下文却不允许反向依赖 rag 的问题。</p>
 */
public final class TenantContextSnapshot {

    /**
     * 跨线程传播时写入 {@code RunnableConfig} metadata 的键名。
     *
     * <p>graph 框架会把 config 的 metadata 原样放进 {@code ToolContext} 交给
     * {@code ToolCallback.call(input, toolContext)}，工具因此能在自己的执行线程内取回并
     * {@link #apply()} 本快照。键名必须唯一，避免与框架保留键（{@code _AGENT_*_}）冲突。
     */
    public static final String METADATA_KEY = "rag.tenant-context-snapshot";

    /** 日志 MDC 中 traceId 的键名（与 logback-spring.xml 的 %X{traceId} 一致）。 */
    private static final String MDC_TRACE_ID = "traceId";
    /** 日志 MDC 中 spanId 的键名（与 logback-spring.xml 的 %X{spanId} 一致）。 */
    private static final String MDC_SPAN_ID = "spanId";

    private final Long tenantId;
    private final String tenantCode;
    private final Long userId;
    private final String schema;
    private final String sessionId;
    private final String traceId;
    private final String spanId;

    private TenantContextSnapshot(Long tenantId, String tenantCode, Long userId,
                                  String schema, String sessionId,
                                  String traceId, String spanId) {
        this.tenantId = tenantId;
        this.tenantCode = tenantCode;
        this.userId = userId;
        this.schema = schema;
        this.sessionId = sessionId;
        this.traceId = traceId;
        this.spanId = spanId;
    }

    /**
     * 从当前线程的 TenantContext 与日志 MDC 捕获一次快照。
     *
     * @return 当前请求线程的上下文快照
     */
    public static TenantContextSnapshot captureNow() {
        return new TenantContextSnapshot(
                TenantContext.getTenantId(),
                TenantContext.getTenantCode(),
                TenantContext.getUserId(),
                TenantContext.getSchema(),
                TenantContext.getSessionId(),
                MDC.get(MDC_TRACE_ID),
                MDC.get(MDC_SPAN_ID));
    }

    /**
     * 手动构造快照（供崩溃补偿等无请求上下文的线程使用）。
     * 仅需 schema 与 tenantId，其余字段为空由 {@link #apply()} 跳过。
     *
     * @param tenantId 租户 ID
     * @param schema   租户 schema 名
     * @return 快照
     */
    public static TenantContextSnapshot of(Long tenantId, String schema) {
        return new TenantContextSnapshot(tenantId, null, null, schema, null, null, null);
    }

    /**
     * 从 Map 还原快照（供工作流 checkpoint 反序列化后重建）。
     *
     * <p>graph-core 的 PostgresSaver 会把图 state 序列化成 JSON 落库，审批 resume 时
     * {@code tenantContext} 取回的是普通 Map 而非本类型。若不还原，跨进程重启的审批会在
     * 节点入口 fail-closed，文档永久卡在待审批。tenantId 缺失即返回 null，交由调用方
     * fail-fast，绝不带着不完整上下文去写数据。</p>
     *
     * @param map checkpoint 中的租户上下文，键名与本类字段一致
     * @return 还原出的快照；map 为空或无 tenantId 时返回 null
     */
    public static TenantContextSnapshot fromMap(java.util.Map<String, Object> map) {
        Long tenantId = asLong(map == null ? null : map.get("tenantId"));
        if (tenantId == null) {
            return null;
        }
        return new TenantContextSnapshot(tenantId,
                asString(map.get("tenantCode")),
                asLong(map.get("userId")),
                asString(map.get("schema")),
                asString(map.get("sessionId")),
                asString(map.get("traceId")),
                asString(map.get("spanId")));
    }

    /** JSON 数字可能是 Integer/Long/Double，宽松取值，解析不出即视为缺失。 */
    private static Long asLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 将快照写回当前线程的 TenantContext 与日志 MDC。
     *
     * <p>仅写回非空字段，避免覆盖线程中可能存在的其他上下文。
     * MDC 的 traceId/spanId 仅当请求线程存在有效链路时才写回，未启用追踪时保持空值，
     * 以保证 worker 线程的日志链路标识与主请求链路一致。</p>
     */
    public void apply() {
        if (tenantId != null) {
            TenantContext.setTenantId(tenantId);
        }
        if (tenantCode != null) {
            TenantContext.setTenantCode(tenantCode);
        }
        if (userId != null) {
            TenantContext.setUserId(userId);
        }
        if (schema != null) {
            TenantContext.setSchema(schema);
        }
        if (sessionId != null) {
            TenantContext.setSessionId(sessionId);
        }
        // 恢复日志链路标识，使 worker 线程日志可与请求线程归入同一条 trace
        if (traceId != null) {
            MDC.put(MDC_TRACE_ID, traceId);
        }
        if (spanId != null) {
            MDC.put(MDC_SPAN_ID, spanId);
        }
    }

    /**
     * 清理当前线程的 TenantContext 与本次写回的日志 MDC 链路标识，
     * 避免线程池复用残留上下文。
     */
    public void clear() {
        TenantContext.clear();
        MDC.remove(MDC_TRACE_ID);
        MDC.remove(MDC_SPAN_ID);
    }

    /** @return 租户 ID（供 fail-closed 断言读取 expected 值） */
    public Long getTenantId() {
        return tenantId;
    }

    /** @return 租户 schema 名（供 fail-closed 断言读取 expected 值） */
    public String getSchema() {
        return schema;
    }

    /** @return 租户编码，审批 resume 重建快照时用 */
    public String getTenantCode() {
        return tenantCode;
    }

    /** @return 发起请求的用户 ID，审批 resume 重建快照时用（不得取成审批人） */
    public Long getUserId() {
        return userId;
    }

    /** @return 会话 ID，审批 resume 时用于落库归属 */
    public String getSessionId() {
        return sessionId;
    }
}