package com.company.rag.bootstrap;

import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import com.company.rag.tenant.service.impl.TenantServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 双轨 DDL 漂移守卫（spec §5.2）：对<b>没有</b>单一 DDL 源类兜底的两张表
 * {@code answer_eval_result} / {@code document_pipeline_state}，外加一处跨表列一致性
 * {@code rag_session.feedback}，比对「新建租户侧」与「存量租户迁移侧」两份手抄 DDL 副本。
 * {@code tool_approval_request} 不纳入——既有 {@link ToolApprovalDdlConsistencyTest}（7 例）已覆盖，
 * 重复守卫只会多出一处要同步维护的正则。
 *
 * <p><b>放在 bootstrap 模块</b>：只有它能同时看到 tenant 侧与 runner 侧（先例
 * {@link ToolApprovalDdlConsistencyTest}）。<b>本类完全不读 {@code sql/} 目录</b>：bootstrap 没有
 * {@code <testResources>} 挂载，新增一份会在第二个模块复制同一套挂载、形成新的同步面。</p>
 *
 * <h3>5 个解析模式 + 1 条归一化规则</h3>
 * <ol>
 *   <li>{@code ADD_COLUMN}（{@link #addColumn}）：
 *       {@code ALTER TABLE x.tbl ADD COLUMN [IF NOT EXISTS] col TYPE...}，第 1 组列名、
 *       第 2 组类型 + 约束原文。<b>不得</b>复用 {@code ToolApprovalDdlConsistencyTest} 的版本——
 *       那个要求 {@code IF NOT EXISTS}，而 runner 的 feedback 列没有该子句，匹配为空即假绿；</li>
 *   <li>{@code ADD_COLUMN_TYPE}（{@link #normalizeType}，配合模式 1 的第 2 组）：归一化规则，
 *       不解析 DDL 文本，故无返回值可自检；</li>
 *   <li>{@code CREATE_INDEX}（{@link #createIndex}）：
 *       {@code CREATE [UNIQUE] INDEX [IF NOT EXISTS] name ON tbl (cols)}，第 1 组索引名、第 2 组列。
 *       {@code UNIQUE} 分支必须覆盖，否则整体漏掉唯一索引；</li>
 *   <li>{@code GRANT_ON_TABLE}（{@link #grantOnTable}）：
 *       {@code GRANT privs ON [TABLE] x.tbl TO role}，第 2 组角色；</li>
 *   <li>{@code GRANT_ON_SEQUENCE}（{@link #grantOnSequence}）：
 *       {@code GRANT privs ON SEQUENCE x.tbl_id_seq TO role}，第 2 组角色。缺它则
 *       {@code answer_eval_result} 的 tenant 侧唯一 GRANT（序列授权）不被捕获、断言静默漏判；</li>
 *   <li>{@code CREATE_TABLE_COLUMNS}（{@link #columnDefinitions}）：先用正则定位<b>目标表那一条</b>
 *       {@code CREATE TABLE} 的左括号（两侧返回的都是含多张表的整串，取首个左括号会解析到
 *       {@code rag_document}），再由该括号扫到深度 0 的配对右括号，按顶层逗号切分，
 *       跳过以 {@code CONSTRAINT} / {@code PRIMARY KEY} / {@code UNIQUE} / {@code FOREIGN KEY} /
 *       {@code CHECK} 开头的片段、空行与 {@code --} 注释行，取每段首个标识符为列名；
 *       表名未命中直接断言失败并打印原文。</li>
 * </ol>
 *
 * <p>归一化规则（第 6 行，{@link #normalizeType}）：① 折叠连续空白为单空格；② 转大写；
 * ③ 去掉行尾 {@code ,} 与 {@code;}；④ <b>不去掉</b> {@code NOT NULL} / {@code DEFAULT}
 * （它们正是该断言的目的）。归一化后 {@code equals} 比对。</p>
 *
 * <p><b>本类正则一律禁止用 {@code String.format} 渲染</b>：表名统一用 {@code Pattern.quote} 包住后
 * 字符串拼接，避免模式中的字符类与 {@code %s} 冲突。</p>
 *
 * <p><b>两侧一律以 {@code tenant_abc} 渲染</b>（沿用 {@link ToolApprovalDdlConsistencyTest} 的约定），
 * 反射取到的都是已格式化的具体 schema 名，解析前无需还原占位符；但索引名比对前统一用
 * {@link #stripSchemaPrefix} 剥掉 {@code tenant_abc_} 前缀，避免两侧渲染时机不同产生假红。</p>
 *
 * <h3>三条强制自检（防假绿的最后一道闸）</h3>
 * <ol>
 *   <li>解析器非空自检：每个解析器返回前 {@code assertFalse(isEmpty)}，让「正则写错」表现为明确的红，
 *       而不是「两侧都空 ⇒ 通过」的静默绿。GRANT 序列模式在 {@code document_pipeline_state} 上
 *       本就应返回空，该组合显式跳过自检（理由见下）；</li>
 *   <li>失败消息打印两侧原文（actual 与 expected 集合），否则红了无法判断是正则失效还是真实差异；</li>
 *   <li>{@code contains} 类断言（RLS / GRANT）的输入必须先过目标表语句片段提取器
 *       {@link #tableStatementFragment} 并 {@code assertFalse(isBlank)}。</li>
 * </ol>
 *
 * <h3>已登记的有意差异（守卫<b>不做</b>机器全等，勿误判为漏写）</h3>
 * <ol>
 *   <li>{@code rag_session.feedback} 索引列不同：tenant 侧 {@code (tenant_id, feedback)} 两列、
 *       runner 侧 {@code (feedback)} 单列 ⇒ 只比索引名，列部分整体不比；</li>
 *   <li>{@code rag_session.feedback} 可空性：{@code init.sql} 是可空 {@code SMALLINT DEFAULT 0}，
 *       代码两侧是 {@code NOT NULL} ⇒ 本列只比 {@code TenantServiceImpl} 与 runner 两侧，
 *       不纳入 {@code init.sql}（本类也不读 {@code init.sql}，见首段）；</li>
 *   <li>{@code document_pipeline_state} 的表级 GRANT 只在 runner 侧，tenant 侧靠
 *       {@code createTenantSchema} 的 {@code ON ALL TABLES IN SCHEMA} 批量授权（该段内联、不可反射）
 *       ⇒ 该表 GRANT 只比 runner 侧；其序列 GRANT 两侧都无，故该组合跳过自检 1；</li>
 *   <li>{@code answer_eval_result} 的表级 GRANT 同样只在 runner 侧，但<b>序列 GRANT 两侧都有</b>，
 *       故该表的序列授权做机器比对。</li>
 * </ol>
 */
class DdlSyncGuardTest {

    private static final String SCHEMA = "tenant_abc";

    /** runner 侧 DDL 常量名（spec §3.2 的提取，是本守卫的前置依赖）。 */
    private static final String ANSWER_EVAL_DDL_FIELD = "ANSWER_EVAL_RESULT_DDL";
    private static final String PIPELINE_DDL_FIELD = "DOCUMENT_PIPELINE_STATE_DDL";

    private static final String ANSWER_EVAL_TABLE = "answer_eval_result";
    private static final String PIPELINE_TABLE = "document_pipeline_state";
    private static final String SESSION_TABLE = "rag_session";

    private static final String GRANT_ROLE = "company_rag_app";

    /** RLS 四件套的判定关键字（spec §5.2 各表断言）。 */
    private static final List<String> RLS_CLAUSES = List.of("ENABLE", "FORCE");
    private static final List<String> RLS_POLICY_KEYWORDS = List.of("DROP POLICY", "CREATE POLICY");

    /** 表体里需要跳过的约束片段前缀。 */
    private static final List<String> CONSTRAINT_PREFIXES =
            List.of("CONSTRAINT", "PRIMARY KEY", "UNIQUE", "FOREIGN KEY", "CHECK");

    // ------------------------------------------------------------ 断言：answer_eval_result

    /** 存量迁移与新建租户的 answer_eval_result 列名集合必须完全一致（缺列会让评估结果写入静默失败）。 */
    @Test
    void answerEvalResult_columnNames_matchBothCopies() {
        assertEquals(columnDefinitions(newTenantCreateTableSql(), ANSWER_EVAL_TABLE),
                columnDefinitions(runnerDdl(ANSWER_EVAL_DDL_FIELD), ANSWER_EVAL_TABLE),
                "answer_eval_result 列名集合漂移，tenant 侧列=" + columnDefinitions(newTenantCreateTableSql(), ANSWER_EVAL_TABLE)
                        + "，runner 侧列=" + columnDefinitions(runnerDdl(ANSWER_EVAL_DDL_FIELD), ANSWER_EVAL_TABLE));
    }

    /** 两侧的 answer_eval_result 索引名必须一致（本表两侧索引列相同，故一并比对列）。 */
    @Test
    void answerEvalResult_indexNames_matchBothCopies() {
        assertEquals(indexNames(newTenantCreateIndexSql(), ANSWER_EVAL_TABLE),
                indexNames(runnerDdl(ANSWER_EVAL_DDL_FIELD), ANSWER_EVAL_TABLE),
                "answer_eval_result 索引名漂移，tenant 侧=" + indexNames(newTenantCreateIndexSql(), ANSWER_EVAL_TABLE)
                        + "，runner 侧=" + indexNames(runnerDdl(ANSWER_EVAL_DDL_FIELD), ANSWER_EVAL_TABLE));
    }

    /**
     * answer_eval_result 的 RLS 四件套两侧都在；授权角色两侧都是 {@code company_rag_app}。
     * 表级 GRANT 只在 runner 侧（已登记差异 4），序列 GRANT 两侧都有，故序列角色做机器比对。
     */
    @Test
    void answerEvalResult_rlsAndGrantRoles_matchBothCopies() {
        String tenantFragment = tableStatementFragment(newTenantCreateTableSql(), ANSWER_EVAL_TABLE);
        String runnerFragment = tableStatementFragment(runnerDdl(ANSWER_EVAL_DDL_FIELD), ANSWER_EVAL_TABLE);
        assertRlsPresent(tenantFragment, ANSWER_EVAL_TABLE, "tenant");
        assertRlsPresent(runnerFragment, ANSWER_EVAL_TABLE, "runner");

        Set<String> tenantSequenceRoles =
                grantRoles(grantOnSequence(ANSWER_EVAL_TABLE), tenantFragment, "tenant 侧 answer_eval_result 序列");
        Set<String> runnerSequenceRoles =
                grantRoles(grantOnSequence(ANSWER_EVAL_TABLE), runnerFragment, "runner 侧 answer_eval_result 序列");
        assertEquals(Set.of(GRANT_ROLE), tenantSequenceRoles,
                "tenant 侧 answer_eval_result 的序列授权角色应为 " + GRANT_ROLE);
        assertEquals(tenantSequenceRoles, runnerSequenceRoles,
                "answer_eval_result 序列授权角色漂移，tenant 侧=" + tenantSequenceRoles
                        + "，runner 侧=" + runnerSequenceRoles);
        assertEquals(Set.of(GRANT_ROLE),
                grantRoles(grantOnTable(ANSWER_EVAL_TABLE), runnerFragment, "runner 侧 answer_eval_result 表级"),
                "runner 侧 answer_eval_result 的表级授权角色应为 " + GRANT_ROLE);
    }

    // ------------------------------------------------------------ 断言：document_pipeline_state

    /** 存量迁移与新建租户的 document_pipeline_state 列名集合必须完全一致（缺列会让分步 ETL 写状态失败）。 */
    @Test
    void documentPipelineState_columnNames_matchBothCopies() {
        assertEquals(columnDefinitions(newTenantCreateTableSql(), PIPELINE_TABLE),
                columnDefinitions(runnerDdl(PIPELINE_DDL_FIELD), PIPELINE_TABLE),
                "document_pipeline_state 列名集合漂移，tenant 侧列="
                        + columnDefinitions(newTenantCreateTableSql(), PIPELINE_TABLE) + "，runner 侧列="
                        + columnDefinitions(runnerDdl(PIPELINE_DDL_FIELD), PIPELINE_TABLE));
    }

    /** 两侧的 document_pipeline_state 索引名必须一致。 */
    @Test
    void documentPipelineState_indexNames_matchBothCopies() {
        assertEquals(indexNames(newTenantCreateIndexSql(), PIPELINE_TABLE),
                indexNames(runnerDdl(PIPELINE_DDL_FIELD), PIPELINE_TABLE),
                "document_pipeline_state 索引名漂移，tenant 侧="
                        + indexNames(newTenantCreateIndexSql(), PIPELINE_TABLE) + "，runner 侧="
                        + indexNames(runnerDdl(PIPELINE_DDL_FIELD), PIPELINE_TABLE));
    }

    /**
     * document_pipeline_state 的 RLS 两侧一致；GRANT 只落 runner 侧，并把「tenant 侧无该表 GRANT」
     * 这条有意差异钉成断言——将来有人补上 tenant 侧 GRANT，本用例会红并强制其更新类 javadoc 差异登记。
     */
    @Test
    void documentPipelineState_rlsMatches_tableGrantIsRunnerSideOnlyByDesign() {
        String tenantFragment = tableStatementFragment(newTenantCreateTableSql(), PIPELINE_TABLE);
        String runnerFragment = tableStatementFragment(runnerDdl(PIPELINE_DDL_FIELD), PIPELINE_TABLE);
        assertRlsPresent(tenantFragment, PIPELINE_TABLE, "tenant");
        assertRlsPresent(runnerFragment, PIPELINE_TABLE, "runner");

        assertEquals(Set.of(GRANT_ROLE),
                grantRoles(grantOnTable(PIPELINE_TABLE), runnerFragment, "runner 侧 document_pipeline_state 表级"),
                "runner 侧 document_pipeline_state 的表级授权角色应为 " + GRANT_ROLE);
        // 已登记有意差异 3：tenant 侧该表无任何 GRANT（走 createTenantSchema 的 schema 级批量授权，
        // 该段内联不可反射），故此处用「应为空」钉住形态，不参与角色比对。
        assertTrue(grantRoles(grantOnTable(PIPELINE_TABLE), tenantFragment).isEmpty(),
                "tenant 侧本不应有 document_pipeline_state 的表级 GRANT。若此处变红说明该差异已消失，"
                        + "须同步更新类 javadoc「已登记有意差异」第 3 条与 D2 文档");
    }

    // ------------------------------------------------------------ 断言：rag_session.feedback

    /**
     * {@code rag_session.feedback} 的类型 / 默认值一致性。
     *
     * <p>runner 侧是 {@code ALTER TABLE ... ADD COLUMN}（模式 1 的第 2 组），tenant 侧该列在
     * {@code CREATE TABLE} 表体内（模式 6 的列定义原文）——本守卫唯一需要跨模式取同一列定义的断言，
     * 故走 {@link #columnDefinition}。归一化后必须 {@code equals}，否则
     * {@code SMALLINT} / {@code NOT NULL} / {@code DEFAULT 0} 三项差异会全部漏判。</p>
     */
    @Test
    void ragSessionFeedback_columnTypeAndDefault_matchesCodeSides() {
        String runnerAddColumn = runnerStatementMatching(addColumn(SESSION_TABLE), SESSION_TABLE);
        Matcher runnerMatcher = addColumn(SESSION_TABLE).matcher(runnerAddColumn);
        assertTrue(runnerMatcher.find(), "runner 侧未解析到 feedback 的 ADD COLUMN，原文=" + runnerAddColumn);
        assertEquals("feedback", runnerMatcher.group(1).toLowerCase(Locale.ROOT),
                "runner 侧新增列名应为 feedback，actual=" + runnerMatcher.group(1));

        String tenantDefinition = columnDefinition(newTenantCreateTableSql(), SESSION_TABLE, "feedback");
        assertEquals(normalizeType(stripColumnName(tenantDefinition)), normalizeType(runnerMatcher.group(2)),
                "rag_session.feedback 的类型/默认值漂移，tenant 侧原文=" + tenantDefinition
                        + "（归一化 " + normalizeType(stripColumnName(tenantDefinition)) + "），runner 侧原文="
                        + runnerMatcher.group(2) + "（归一化 " + normalizeType(runnerMatcher.group(2)) + "）");
    }

    /**
     * 两侧的 {@code idx_<schema>_session_feedback} 索引名必须一致。
     * <b>只比名字、不比列</b>：tenant 侧 {@code (tenant_id, feedback)}、runner 侧 {@code (feedback)}，
     * 属类 javadoc「已登记有意差异」第 1 条，做全等比对第一版就会红。
     */
    @Test
    void ragSessionFeedback_indexName_matchesBothCopies() {
        String expected = "idx_<schema>_session_feedback";
        assertTrue(indexNames(newTenantCreateIndexSql(), SESSION_TABLE).contains(expected),
                "tenant 侧缺少 feedback 索引，actual=" + indexNames(newTenantCreateIndexSql(), SESSION_TABLE));
        assertEquals(Set.of(expected),
                indexNames(String.join(";\n", runnerFeedbackStatements()), SESSION_TABLE),
                "runner 侧 feedback 索引名应与新建租户侧同名（列差异属已登记有意差异，不比列）");
    }

    // ------------------------------------------------------------ 解析模式与强制自检

    /** 模式 1：ADD COLUMN 的正则，第 1 组列名、第 2 组类型 + 约束原文。 */
    private Pattern addColumn(String table) {
        return Pattern.compile("(?i)ALTER\\s+TABLE\\s+(?:IF\\s+EXISTS\\s+)?[\\w\".]*"
                + Pattern.quote(table) + "\\s+ADD\\s+COLUMN\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(\\w+)\\s+([^;]+)");
    }

    /** 模式 3：CREATE [UNIQUE] INDEX 的正则，第 1 组索引名、第 2 组列。 */
    private Pattern createIndex(String table) {
        return Pattern.compile("(?i)CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?"
                + "(\\w+)\\s+ON\\s+[\\w\".]*" + Pattern.quote(table) + "\\s*\\(([^)]*)\\)");
    }

    /** 模式 4：表级 GRANT 的正则，第 2 组角色。 */
    private Pattern grantOnTable(String table) {
        return Pattern.compile("(?i)GRANT\\s+([\\w\\s,]+?)\\s+ON\\s+(?:TABLE\\s+)?[\\w\".]*"
                + Pattern.quote(table) + "\\s+TO\\s+(\\w+)");
    }

    /** 模式 5：序列 GRANT 的正则，第 2 组角色。 */
    private Pattern grantOnSequence(String table) {
        return Pattern.compile("(?i)GRANT\\s+([\\w\\s,]+?)\\s+ON\\s+SEQUENCE\\s+[\\w\".]*"
                + Pattern.quote(table) + "_id_seq\\s+TO\\s+(\\w+)");
    }

    /** 模式 3 的执行体：取索引名并剥掉 schema 前缀，含自检 1。 */
    private Set<String> indexNames(String ddl, String table) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = createIndex(table).matcher(ddl);
        while (m.find()) {
            names.add(stripSchemaPrefix(m.group(1).toLowerCase(Locale.ROOT)));
        }
        assertFalse(names.isEmpty(), "解析器 CREATE_INDEX 在 " + table + " 上返回空集合，正则已失效");
        return names;
    }

    /** 模式 4/5 的执行体，含自检 1（空集合直接红，防「两侧都空 ⇒ 通过」的假绿）。 */
    private Set<String> grantRoles(Pattern pattern, String fragment, String label) {
        Set<String> roles = grantRoles(pattern, fragment);
        assertFalse(roles.isEmpty(), "解析器 GRANT 在「" + label + "」上返回空集合，正则已失效或该侧缺授权");
        return roles;
    }

    /** 不带自检的取角色版本，仅供「已登记为空」的差异分支使用。 */
    private Set<String> grantRoles(Pattern pattern, String fragment) {
        Set<String> roles = new LinkedHashSet<>();
        Matcher m = pattern.matcher(fragment);
        while (m.find()) {
            roles.add(m.group(2).toLowerCase(Locale.ROOT));
        }
        return roles;
    }

    /** 模式 6：目标表 {@code CREATE TABLE} 表体 → 列名集合（保持声明顺序），含自检 1。 */
    private Set<String> columnDefinitions(String ddl, String table) {
        Set<String> columns = new LinkedHashSet<>();
        for (String definition : columnDefinitionList(ddl, table)) {
            int space = definition.indexOf(' ');
            columns.add((space < 0 ? definition : definition.substring(0, space)).toLowerCase(Locale.ROOT));
        }
        assertFalse(columns.isEmpty(), "解析器 CREATE_TABLE_COLUMNS 在 " + table + " 上返回空集合，正则已失效");
        return columns;
    }

    /**
     * 模式 6 的跨模式取列定义：按列名取「列名 + 类型」原文（spec §5.2 要求单独抽出的辅助方法）。
     * 未命中直接失败并打印该表全部列名，不静默返回 null。
     */
    private String columnDefinition(String ddl, String table, String column) {
        for (String definition : columnDefinitionList(ddl, table)) {
            if (definition.toLowerCase(Locale.ROOT).startsWith(column.toLowerCase(Locale.ROOT) + " ")) {
                return normalizeType(definition);
            }
        }
        throw new AssertionError("表 " + table + " 的表体未解析出列 " + column
                + "，已解析列=" + columnDefinitions(ddl, table) + "，两侧原文片段=\n"
                + tableStatementFragment(ddl, table));
    }

    /** 定位目标表那条 CREATE TABLE 的表体，按顶层逗号切分并跳过约束行/空行/注释行。 */
    private List<String> columnDefinitionList(String ddl, String table) {
        Matcher head = Pattern.compile("(?i)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[\\w\".]*"
                + Pattern.quote(table) + "\\s*\\(").matcher(ddl);
        assertTrue(head.find(), "DDL 中未找到 " + table + " 的 CREATE TABLE 语句，原文片段=\n"
                + abbreviate(ddl));
        int open = head.end() - 1;
        int depth = 0;
        int close = -1;
        for (int i = open; i < ddl.length(); i++) {
            char c = ddl.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                close = i;
                break;
            }
        }
        assertTrue(close > open, table + " 的 CREATE TABLE 表体括号未配对，原文片段=\n" + abbreviate(ddl));

        List<String> definitions = new ArrayList<>();
        for (String fragment : splitTopLevelCommas(ddl.substring(open + 1, close))) {
            String definition = normalizeType(stripCommentLines(fragment));
            if (definition.isEmpty() || startsWithConstraint(definition)) {
                continue;
            }
            definitions.add(definition);
        }
        return definitions;
    }

    /** 按顶层逗号（括号深度 0）切分表体，避免把 {@code now()} / {@code VARCHAR(16)} 内的逗号当分隔符。 */
    private List<String> splitTopLevelCommas(String body) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                parts.add(body.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(body.substring(start));
        return parts;
    }

    private boolean startsWithConstraint(String definition) {
        for (String keyword : CONSTRAINT_PREFIXES) {
            if (definition.startsWith(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String stripCommentLines(String fragment) {
        StringBuilder kept = new StringBuilder();
        for (String line : fragment.split("\n")) {
            if (!line.trim().startsWith("--")) {
                kept.append(line).append('\n');
            }
        }
        return kept.toString();
    }

    /** 去掉列定义原文的列名，只留类型 + 约束，供归一化后与 ADD COLUMN 第 2 组比对。 */
    private String stripColumnName(String definition) {
        int space = definition.indexOf(' ');
        return space < 0 ? "" : definition.substring(space + 1);
    }

    /** 归一化规则：折叠空白 → 大写 → 去行尾逗号/分号；保留 NOT NULL 与 DEFAULT。 */
    private String normalizeType(String raw) {
        return raw.replaceAll("\\s+", " ")
                .trim()
                .toUpperCase(Locale.ROOT)
                .replaceAll("[,;]+$", "")
                .trim();
    }

    /** 索引名两侧渲染时机可能不同，统一剥成 {@code idx_<schema>_xxx} 再比对。 */
    private String stripSchemaPrefix(String indexName) {
        return indexName.replace(SCHEMA + "_", "<schema>_");
    }

    private void assertRlsPresent(String fragment, String table, String side) {
        for (String clause : RLS_CLAUSES) {
            assertTrue(fragment.toUpperCase(Locale.ROOT)
                            .contains(clause + " ROW LEVEL SECURITY"),
                    side + " 侧缺少 " + table + " 的 " + clause + " ROW LEVEL SECURITY，片段=\n" + fragment);
        }
        for (String keyword : RLS_POLICY_KEYWORDS) {
            assertTrue(fragment.toUpperCase(Locale.ROOT).contains(keyword)
                            && fragment.toLowerCase(Locale.ROOT).contains(table),
                    side + " 侧缺少 " + table + " 的 " + keyword + "，片段=\n" + fragment);
        }
    }

    /**
     * 自检 3：目标表语句片段提取器。RLS / GRANT 这类 {@code contains} 断言在空输入上会真空通过，
     * 故其输入必须先过本方法并保证非空白。
     */
    private String tableStatementFragment(String ddl, String table) {
        List<String> hit = new ArrayList<>();
        for (String statement : ddl.split(";")) {
            if (statement.toLowerCase(Locale.ROOT).contains(table)) {
                hit.add(statement.trim());
            }
        }
        String fragment = String.join(";\n", hit);
        assertFalse(fragment.isBlank(), "目标表 " + table + " 的语句片段为空，contains 类断言将真空通过");
        return fragment;
    }

    private String abbreviate(String ddl) {
        return ddl.length() <= 1200 ? ddl : ddl.substring(0, 1200) + "...";
    }

    // ------------------------------------------------------------ 两侧文本获取

    private TenantServiceImpl newTenantService() {
        // @RequiredArgsConstructor 顺序：tenantMapper, userMapper, userTenantRelMapper, jdbcTemplate, auditLogService
        return new TenantServiceImpl(
                mock(TenantMapper.class),
                mock(UserMapper.class),
                mock(UserTenantRelMapper.class),
                mock(JdbcTemplate.class),
                mock(AuditLogService.class));
    }

    /** tenant 侧建表段（包私有，跨模块只能反射，先例见 ToolApprovalDdlConsistencyTest）。 */
    private String newTenantCreateTableSql() {
        return invokeTenantDdl("buildCreateTableSql");
    }

    /** tenant 侧索引段。 */
    private String newTenantCreateIndexSql() {
        return invokeTenantDdl("buildCreateIndexSql");
    }

    private String invokeTenantDdl(String methodName) {
        try {
            Method m = TenantServiceImpl.class.getDeclaredMethod(methodName, String.class);
            m.setAccessible(true);
            return (String) m.invoke(newTenantService(), SCHEMA);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法反射调用 TenantServiceImpl#" + methodName, e);
        }
    }

    /** runner 侧 DDL 常量：{@code #3}/{@code #5} 的文本块已提为类内常量（spec §5.2 的前置依赖）。 */
    private String runnerDdl(String fieldName) {
        try {
            Field field = SchemaMigrationConfig.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            return ((String) field.get(null)).formatted(SCHEMA);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "无法反射读取 SchemaMigrationConfig#" + fieldName + "（spec §3.2 的常量提取是本守卫的前置依赖）", e);
        }
    }

    /**
     * runner 侧 {@code #1} 的 DDL 文本：它内联在 lambda 内，既无方法也无常量可反射，
     * 故用 mock 跑一次 runner、捕获真正下发给 {@code execute} 的语句（spec §5.2「runner 侧 DDL 文本获取方式」）。
     */
    private List<String> runnerFeedbackStatements() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of(SCHEMA));
        // 桩成「列不存在」，让 ADD COLUMN 分支真正下发，才能解析到 feedback 的类型原文
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false);
        try {
            new SchemaMigrationConfig(jdbcTemplate).migrateRagSessionFeedbackColumn().run(null);
        } catch (Exception e) {
            throw new IllegalStateException("runner #1 迁移执行失败，无法捕获 DDL", e);
        }
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate, atLeastOnce()).execute(captor.capture());
        List<String> statements = captor.getAllValues();
        assertFalse(statements.isEmpty(), "runner #1 未下发任何 DDL，无法解析 feedback 的 ADD COLUMN");
        return statements;
    }

    /** 从捕获的语句列表中取出能被该正则命中的第一条，取不到即失败并打印全部捕获内容。 */
    private String runnerStatementMatching(Pattern pattern, String table) {
        List<String> statements = runnerFeedbackStatements();
        for (String statement : statements) {
            if (pattern.matcher(statement).find()) {
                return statement;
            }
        }
        fail("runner 侧捕获的语句中没有命中 " + table + " 的 ADD COLUMN，捕获内容=" + statements);
        return "";
    }
}
