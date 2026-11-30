package com.company.rag.bootstrap;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 启动期租户 schema 迁移的声明式骨架。
 *
 * <p>只负责「枚举 tenant_% schema → 白名单校验 → 逐 schema 执行 → 按策略处理失败」这段
 * 所有 runner 共用的流程形状；具体 SQL、失败是否阻断、权限类异常如何处置、执行粒度
 * 全部由声明方给出，骨架本身不含任何 DDL 知识，也不内置任何日志措辞。</p>
 *
 * <p><b>唯一豁免：</b>{@link #TENANT_SCHEMAS_SQL} 中的 {@code information_schema.schemata}
 * 是硬约束 1 指定的枚举唯一来源，属"骨架必须持有"的元数据查询，不计入"DDL 知识"；
 * 除该常量外，骨架内不得出现任何表名、列名、{@code GRANT}、{@code POLICY}、
 * {@code CREATE TABLE}、{@code ADD COLUMN}、{@code ALTER TABLE}、{@code CREATE INDEX}。
 * 纯净度 grep 判据见 plan Task 6（分三条命令：剔除注释行后 DDL 知识词零命中 + 剔除注释行后
 * {@code information_schema} 恰好 1 行 + 本段豁免说明存在）。
 * <b>注意：本 javadoc 自身必然包含上述禁用词与 {@code information_schema}，故 grep 必须先剔除
 * 注释行（{@code ^\s*(\*|/\*|//)}），否则门禁必红。</b></p>
 */
@Slf4j
final class TenantSchemaMigration {

    /** schema 名白名单，收敛自 SchemaMigrationConfig 内 4 处重复正则。 */
    static final Pattern LEGAL_SCHEMA_NAME = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    /** 枚举租户 schema 的唯一 SQL（硬约束 1 的唯一来源，声明方不得自备）。 */
    static final String TENANT_SCHEMAS_SQL =
            "SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%'";

    /** 单 schema 失败后是否中断其余 schema。 */
    enum SchemaFailure { CONTINUE, ABORT }

    /** 权限类异常（{@link #isOwnerPrivilegeError}）的处置策略。 */
    enum OwnerPolicy {
        /** 降为 warn 且不计入失败清单（#1/#3/#5/#6/#7/#8）。 */
        DOWNGRADE,
        /** 不降级，按普通失败处理（#4：降级会导致静默缺列）。 */
        STRICT,
        /** 不做权限判定，任何异常一律 warn 且不计入失败（#9）。 */
        ALWAYS_WARN
    }

    /** 枚举阶段（schema 查询自身）失败时的处置。 */
    enum EnumerationFailure {
        /** 吞掉，仅回调 fatalReporter 记录（#1/#2/#3/#5）。 */
        SWALLOW,
        /** 原样向上抛，使启动失败（#6/#7/#8/#9 现状）。 */
        PROPAGATE,
        /** 回调 fatalReporter 后包装为 IllegalStateException 抛出（#4）。 */
        FAIL_FAST
    }

    /**
     * 迁移动作：入参为已通过白名单校验的 schema 名。
     *
     * <p><b>返回 {@link Outcome} 而非 void</b>：#1/#2 的汇总日志是「成功 {} 个，跳过 {} 个」
     * 两个数，"跳过"= 列已是目标态、本轮无需 DDL，属 Action 内部语义，骨架无从推导。
     * #3–#9 只关心一个总数，统一返回 {@code migrated()} 即可。</p>
     */
    @FunctionalInterface
    interface Action {
        Outcome apply(String schemaName) throws Exception;
    }

    /** Action 的回报：本 schema 是「执行了迁移」还是「因已是目标态而跳过」。 */
    enum Kind { MIGRATED, SKIPPED }

    /** 不可变回报值。 */
    record Outcome(Kind kind) {
        static Outcome migrated() {
            return new Outcome(Kind.MIGRATED);
        }

        static Outcome skipped() {
            return new Outcome(Kind.SKIPPED);
        }
    }

    /**
     * 单 schema 失败回调。<b>除 {@link OwnerPolicy#ALWAYS_WARN} 外</b>，ownerPrivilege 由骨架
     * 判定后传入；日志措辞与级别由声明方决定。
     *
     * <p>{@link OwnerPolicy#ALWAYS_WARN} 下骨架<b>不做权限判定</b>，该参数恒传 {@code false}，
     * 声明方必须忽略它（#9 的现状是任何异常一律 warn，不区分是否权限类）。</p>
     *
     * <p>注：回调签名自带 {@code schemaName}，但现状 #3/#5 的失败日志是「整轮单条、不含 schema
     * 名」，这两个 runner 的声明方<b>必须忽略该参数</b>才能逐字匹配现状。</p>
     */
    @FunctionalInterface
    interface FailureReporter {
        void onSchemaFailure(String schemaName, Exception error, boolean ownerPrivilege);
    }

    /** 枚举阶段失败回调（仅 SWALLOW / FAIL_FAST 会调用；PROPAGATE 不打日志直接抛）。 */
    @FunctionalInterface
    interface FatalReporter {
        void onEnumerationFailure(Exception error);
    }

    /**
     * 枚举<b>成功</b>回调：在 schema 查询成功之后、过滤非法名之前调用一次。
     *
     * <p>存在的唯一理由是 #1 的 {@code log.info("发现 {} 个租户 schema: {}", size, list)}
     * 必须打在<b>全部 DDL 日志之前</b>。若改为在 {@code run()} 返回后由声明方补打，该条会漂到
     * "迁移完成"之后，日志顺序倒置。</p>
     */
    @FunctionalInterface
    interface EnumerationReporter {
        void onEnumerated(List<String> rawSchemas);
    }

    /**
     * 迁移结果。
     *
     * <ul>
     *   <li>{@code processed}：Action 返回 {@code MIGRATED} 的 schema 数（异常一律不计，含权限类降级）；</li>
     *   <li>{@code skipped}：Action 返回 {@code SKIPPED} 的 schema 数；</li>
     *   <li>{@code failedSchemas}：失败清单（非法名不计入）；</li>
     *   <li>{@code completed=false}：未走完正常流程（枚举阶段失败，或 ABORT 提前中断）。
     *       声明方据此<b>跳过汇总日志</b>——现状 #1–#5 的汇总日志在 try 内、失败时不会打印。</li>
     * </ul>
     */
    record Result(int processed, int skipped, List<String> failedSchemas, boolean completed) {
        Result {
            failedSchemas = List.copyOf(failedSchemas);
        }
    }

    /**
     * 迁移声明：名称 + 3 个策略开关。单独成 record 是为了让构造器参数不超 5 个（conventions.md:35）。
     *
     * <p>{@code name} 同时用于日志与异常消息（见 {@link #throwIfFailed} 与 FAIL_FAST 的包装消息）。</p>
     */
    record Spec(String name, SchemaFailure schemaFailure,
                OwnerPolicy ownerPolicy, EnumerationFailure enumerationFailure) {
    }

    /**
     * 三个日志回调的聚合。
     *
     * <p>打包成 record 不是为"好看"，而是为了给 {@link JdbcTemplate} 腾出构造器槽位：骨架必须
     * 自己执行 {@link #TENANT_SCHEMAS_SQL} 枚举 schema（硬约束 1）。把三个回调收进本 record 后，
     * 构造器为 4 个参数（{@code jdbcTemplate} + {@code spec} + {@code action} + {@code reporters}），
     * 满足 {@code conventions.md:35}（≤5 参数）。</p>
     */
    record Reporters(FailureReporter onSchemaFailure,
                     FatalReporter onEnumerationFailure,
                     EnumerationReporter onEnumerated) {

        /** 只有失败回调、无枚举期日志的常见形态（#2–#9 用它）。 */
        static Reporters of(FailureReporter onSchemaFailure, FatalReporter onEnumerationFailure) {
            return new Reporters(onSchemaFailure, onEnumerationFailure, raw -> {
            });
        }
    }

    private final JdbcTemplate jdbcTemplate;
    private final Spec spec;
    private final Action action;
    private final Reporters reporters;

    /**
     * @param jdbcTemplate 枚举 {@link #TENANT_SCHEMAS_SQL} 的唯一入口
     * @param spec         迁移声明（名称 + 3 个策略开关）
     * @param action       单 schema 动作（回报 MIGRATED / SKIPPED）
     * @param reporters    三个日志回调（失败 / 枚举失败 / 枚举成功）
     */
    TenantSchemaMigration(JdbcTemplate jdbcTemplate, Spec spec, Action action, Reporters reporters) {
        this.jdbcTemplate = jdbcTemplate;
        this.spec = spec;
        this.action = action;
        this.reporters = reporters;
    }

    /**
     * 执行迁移并返回计数结果；@Bean 方法体内调用它并自行打印「开始执行…」「…迁移完成：…」两条日志。
     *
     * <p>本方法<b>只</b>在枚举阶段失败时抛出：{@code PROPAGATE} 原样上抛，{@code FAIL_FAST} 包装为
     * {@code IllegalStateException(name + " 表迁移失败", e)}。「存在失败 schema」的 fail-fast
     * <b>不在本方法内抛</b>，改由声明方打完汇总日志后调用 {@link #throwIfFailed}——否则现状的
     * 汇总日志会被跳过（硬约束 4、9）。</p>
     */
    Result run() {
        List<String> rawSchemas;
        try {
            rawSchemas = jdbcTemplate.queryForList(TENANT_SCHEMAS_SQL, String.class);
        } catch (Exception e) {
            return onEnumerationFailure(e);
        }
        // 枚举成功后、过滤非法名之前回调一次原始列表：#1 的「发现 N 个租户 schema」必须早于任何 DDL 日志
        reporters.onEnumerated().onEnumerated(rawSchemas);

        List<String> failedSchemas = new ArrayList<>();
        int processed = 0;
        int skipped = 0;
        boolean completed = true;

        for (String schemaName : rawSchemas) {
            if (schemaName == null || !LEGAL_SCHEMA_NAME.matcher(schemaName).matches()) {
                log.warn("跳过非法 schema 名：{}", schemaName);
                continue;
            }
            try {
                if (action.apply(schemaName).kind() == Kind.SKIPPED) {
                    skipped++;
                } else {
                    processed++;
                }
            } catch (Exception e) {
                // ABORT 优先于权限类降级：是否中断遍历只由 SchemaFailure 决定，
                // 权限类判定只影响日志级别与是否计入失败清单（硬约束 3、5）
                boolean ownerPrivilege = spec.ownerPolicy() != OwnerPolicy.ALWAYS_WARN
                        && isOwnerPrivilegeError(e);
                recordFailure(schemaName, ownerPrivilege, failedSchemas);
                reporters.onSchemaFailure().onSchemaFailure(schemaName, e, ownerPrivilege);
                if (spec.schemaFailure() == SchemaFailure.ABORT) {
                    completed = false;
                    break;
                }
            }
        }
        return new Result(processed, skipped, failedSchemas, completed);
    }

    /**
     * 「有失败 schema 即终止启动」的唯一实现，供声明方在<b>汇总日志之后</b>调用。
     * 消息逐字沿用现状：{@code name + " 表迁移存在失败 schema：" + failedSchemas}。
     *
     * <p>做成静态方法而非塞进 {@code run()}：现状顺序是「先打汇总日志 → 再抛」，抛点必须在
     * 声明方的日志之后，否则日志消失。是否 fail-fast 只由"声明方有没有调用本方法"表达。</p>
     */
    static void throwIfFailed(Spec spec, Result result) {
        if (!result.failedSchemas().isEmpty()) {
            throw new IllegalStateException(
                    spec.name() + " 表迁移存在失败 schema：" + result.failedSchemas());
        }
    }

    /** 按 OwnerPolicy 决定是否计入失败清单；ALWAYS_WARN 与 DOWNGRADE 下的权限类失败均不计入。 */
    private void recordFailure(String schemaName, boolean ownerPrivilege,
                               List<String> failedSchemas) {
        boolean countsAsFailure = spec.ownerPolicy() == OwnerPolicy.STRICT
                || (spec.ownerPolicy() == OwnerPolicy.DOWNGRADE && !ownerPrivilege);
        if (countsAsFailure) {
            failedSchemas.add(schemaName);
        }
    }

    /** 枚举阶段失败：按 EnumerationFailure 三态处置，返回 completed=false 的空结果或抛出。 */
    private Result onEnumerationFailure(Exception error) {
        switch (spec.enumerationFailure()) {
            case SWALLOW -> reporters.onEnumerationFailure().onEnumerationFailure(error);
            case FAIL_FAST -> {
                reporters.onEnumerationFailure().onEnumerationFailure(error);
                throw new IllegalStateException(spec.name() + " 表迁移失败", error);
            }
            // 现状 #6–#9 枚举失败无任何日志，异常直接冒泡
            case PROPAGATE -> {
                throw rethrowAsUnchecked(error);
            }
        }
        return new Result(0, 0, List.of(), false);
    }

    /** 原样上抛：受检异常在现状里不存在（查询只会抛运行时异常），兜底包一层避免吞栈。 */
    private static RuntimeException rethrowAsUnchecked(Exception error) {
        return error instanceof RuntimeException runtimeException
                ? runtimeException
                : new IllegalStateException(error.getMessage(), error);
    }

    /**
     * 判断 DDL 失败是否因「当前角色无表属主权限」所致。
     *
     * <p>在 production 以 company_rag_app（非 superuser、非属主）身份启动时，这些启动期
     * 兜底建表 runner 会对已由迁移/部署方用 superuser 建好的表重复执行权限类 DDL，必然因
     * must be owner 失败。此时报错是「预期噪音」而非故障，降为 warn 可避免每次启动刷误导性
     * error，同时保留对真正失败（非权限类）的 error 可见性。</p>
     */
    private static boolean isOwnerPrivilegeError(Exception e) {
        if (e == null) {
            return false;
        }
        // 逐层剥离 Spring 包装（UncategorizedSQLException → 原 PostgreSQLException 链）
        Throwable cause = e;
        while (cause != null) {
            String msg = cause.getMessage();
            if (msg != null && (msg.contains("must be owner of table")
                    || msg.contains("must be owner of schema")
                    || msg.contains("permission denied"))) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
