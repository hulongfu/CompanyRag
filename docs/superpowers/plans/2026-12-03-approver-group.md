# 审批分组（approver_group）与分组归属门禁 — 实施计划 v1

Spec: `docs/superpowers/specs/2026-12-03-approver-group-design.md`（v1，未提交，HEAD `f253eef`）
范围：`company-rag-common`（`ApproverGroupDdl` 新增 + `WorkflowDdl` 列/约束变更 + `V11`/`V12`/`init.sql` 同步）+ `company-rag-tenant`（`createTenantSchema` 接入建表）+ `company-rag-workflow`（实体/Mapper、DSL 规则、编译、建单、门禁、待办过滤）+ `company-rag-web`（`ApproverGroupService`/`ApproverGroupController`、`approval-center.html` 解绑、`index.html` 分组卡片）+ `company-rag-bootstrap`（启动 runner）+ `api-contracts.md` + `deploy-log.md`
验证策略：窄范围 —— 只跑本计划新增/改动的测试类与所属单模块；**不跑全仓 `mvn test`、不跑 `-Pintegration-test`、不跑任何 `*IT.java`**
基线：HEAD `f253eef`；工作区仅有未提交的 spec 文件 `docs/superpowers/specs/2026-12-03-approver-group-design.md`

> **Shell 前提**：所有命令在 Git Bash 下执行（`-Dtest='A,B'` 与单引号在 cmd 下会假失败）。
> **Maven 前提**：先 `export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"`，所有 `mvn` 带 `-Dmaven.repo.local="$MAVEN_REPO_LOCAL"`。
> **依赖方向前提**：`ApproverGroupDdl` 必须落 `company-rag-common`（`tenant` 白名单只有 `common`，`check-module-deps.sh:28`）；实体/Mapper 落 `company-rag-workflow`；Service/Controller 落 `company-rag-web`。每个 Task 完成后跑 `bash scripts/check-module-deps.sh` 确认未破铁律 R1。

---

## 0. 实施前核验（已实地确认，2026-12-03，cwd `D:/tmp/CompanyRag`）

| 项 | 实测 |
|---|---|
| `WorkflowDdl.TEMPLATE` 的 `workflow_approval_task` 段 | `:98-110`，`approver_role VARCHAR(64) NOT NULL` 在 `:103`，末列 `created_at TIMESTAMP DEFAULT now()` 后直接 `)` ⇒ 加 CONSTRAINT 需补逗号 ✓ |
| `WorkflowDdl.build()` 尾部 | `:166` `GRANT USAGE, SELECT ON SEQUENCE %1$s.workflow_definition_id_seq`，随后 `""" + CHECKPOINT_TEMPLATE + CHECKPOINT_GRANT_TEMPLATE` ✓ |
| `WorkflowDdlTest` 关键断言 | `build_isIdempotentReplaySafe` 断言 `CREATE TABLE IF NOT EXISTS` 恰 5 处（`:186`）；`initSqlAndV7MigrationContainEveryTemplateColumn`（`:204-221`）用 `readClasspath("migrations/...")` 比对不含 schema 的列子串；`readClasspath` 私有方法在 `:190-194` ✓ |
| common 测试资源 | `company-rag-common/pom.xml:64-70` 已 include `init.sql` 与 `migrations/**` ⇒ V11/V12 放 `sql/migrations/` 即可被 classpath 读到，**无需改 pom** ✓ |
| `init.sql` 的 workflow 段 | `:158` 注释「单一 DDL 源…此处仅为结构存档」；`workflow_approval_task` 建表在 `:172-184`（`approver_role VARCHAR(64) NOT NULL` 在 `:177`）；`workflow_definition` 段在 `:210-235` ✓ |
| `TenantServiceImpl.createTenantSchema` | 方法体 `:60-`；workflow 建表在 `:79`，`EvalRegressionReportDdl.build` 在 `:84`；`buildWorkflowTableSql` 在 `:352-357`（含 schema 名白名单二次校验）✓ |
| `TenantServiceImplSchemaTest` | 已存在，构造顺序 `tenantMapper, userMapper, userTenantRelMapper, jdbcTemplate, auditLogService`；风格是「直接调 `buildXxxSql` 断言子串」✓ |
| `SchemaMigrationConfig.migrateWorkflowTables` | `:405-419`，`new Spec("workflow", CONTINUE, DOWNGRADE, PROPAGATE)` + `wholeDdlAction(WorkflowDdl::build)` + `Reporters.of(downgradeFailureReporter(warn, err), e -> { })`；枚举类型在 `TenantSchemaMigration:37-56`，`Spec`/`Reporters` 是 record（`:140`/`:152`）✓ |
| `SchemaMigrationRunnerCoverageTest` | 存在，`new SchemaMigrationConfig(jdbcTemplate)` + `stubSchemas`/`captureExecutedAfterFailure`/`countLogs` helper；每 runner 固定 3 例（正常/边界/异常）共 24 例；段落编号 `#1..#9`（无 `#4`）；单源 DDL 断言写法 `assertThat(executed.getValue()).isEqualTo(XxxDdl.build("tenant_a"))` ✓ |
| `assertCanApprove` | `WorkflowApprovalService:258-269`，`current` 取 `UserContext.getCurrentUserRole()`，空则 403；`need` 为空则**不比对**（fail-open 来源，P2）；调用点 `approve:102` / `reject:124` / `resumeRetry`（spec §4.1-5 已确认无第四处）✓ |
| `createTask` | 5 参重载 `:61-64` 委托 6 参 `:72-88`；全仓调用点仅 `WorkflowInstanceService:131` 与 `:165`（均走 6 参）✓ |
| `WorkflowApprovalService` 构造 | 4 参 `(mapper, instanceMapper, definitionMapper, publisher)`；`instanceService` 走 `@Lazy @Autowired` setter。构造点：主代码无显式 new，测试 6 处 —— `JsonGraphWorkflowIT:272`、`WorkflowInfraIntegrationIT:134`、`ApprovalHistoryQueryTest:45`、`WorkflowApprovalDecisionTest:74`、`WorkflowApprovalServiceResumeEventTest:97`、`WorkflowApprovalServiceTest:46` ✓ |
| `listPending` | `:202-211`，`LambdaQueryWrapper` + `tenantId` + `status='PENDING'` + 可选 `role`；**无分页无排序**；单测零覆盖（`WorkflowApprovalServiceTest` / `ApprovalHistoryQueryTest` 均不含 `listPending`）✓ |
| `WorkflowApprovalTaskMapper` | 已有 4 个 `@Select` 手写 SQL，表名不带 schema 前缀（`search_path` 由 `TenantSchemaInterceptor` 注入）✓ |
| `WorkflowGraphRegistry.approverRoleOf` | 类在 `com.company.rag.workflow.engine`（**不是** `graph` 包）；`:73-84`，def 缺失直接 `return "manager"`，否则 `nodeRoles().getOrDefault(nodeId, "manager")`；`GraphDef` 是其内部 `interface`（`:30`），文件已 `import java.util.Map`（`:16`）⇒ 新默认方法用简名 `Map` ✓ |
| `GraphDef` | 接口含 `graphId/nodes/edges/interruptBeforeNodes/nodeRoles/conditionalEdges`，`nodeRoles` 已有 default 实现（compiler 匿名类显式 override）✓ |
| `JsonGraphCompiler` | `TYPE_INTERRUPT:36`、`CONFIG_APPROVER_ROLE:37`、`DEFAULT_APPROVER_ROLE:38` 均 private；interrupt 分支 `:76-80` 写 `roles` ✓ |
| `GraphSpecValidator` | `CONFIG_APPROVER_ROLE:25` private；规则 3 `checkInterruptNodes:138-149` 只查 `approverRole` ✓ |
| `GraphSpecValidatorTest` | 无 `@BeforeEach`，直接 `new GraphSpecValidator(Set.of(11 个类型))`；helper `n(id,type,config)` / `e(src,tgt,handle)` / `errors(nodes,edges)`；现有 `interruptWithoutApproverRoleRejected:72-78` 断言 `contains("g").contains("approverRole")` ✓ |
| `WorkflowDefinitionService` | 构造 5 参 `(definitionMapper, validator, registry, publisher, objectMapper)`；`validateSpec` 在 `create:92` 与 `update:135` 各一次；`validateSpec:267-272` 抛 `BizException(400, "工作流定义校验失败：…")` ✓ |
| `WorkflowDefinitionServiceTest` | `setUp:55-69` 手动 new，`VALID_SPEC` 是 start→llm→end 三节点；`TenantContext.setTenantId(1L)` + 事务同步已就绪 ✓ |
| `WorkflowDefinitionMapper` | `selectAllForTenant()` 存在（`@Select("SELECT * FROM workflow_definition ORDER BY updated_at DESC")`），A 类反查可直接复用 ✓ |
| `UserContext` | `getCurrentUserId():16` 返回 `Long`，无上下文返回 `null` ✓ |
| `TenantSchemaInterceptor` | `SYSTEM_MODE_MAPPERS:70-74` = `UserMapper/TenantMapper/UserTenantRelMapper/AuditLogMapper`；非白名单 Mapper 无上下文抛 `IllegalStateException` ✓ |
| `TenantMyBatisPlusConfig.ignoreTable` | `:42-52` 豁免 `sys_tenant/sys_user/sys_user_tenant_rel/audit_log` ⇒ 其余表 MP 会**自动追加 `tenant_id` 条件**（含 `approver_group`/`approver_group_member`）✓ |
| `UserMapper.findByTenantId(tenantId, status)` | 存在（`:32-38`），返回 `List<User>`；`User` 有 `username/displayName/role/status` ✓ |
| `UserTenantRelMapper.findUserIdsByTenantId(tenantId)` | 存在 ⇒ `candidate-users` 可用它取本租户 userId 集合再过滤 ✓ |
| 异常类 | `BizException(int code, String msg)` + `forbidden/notFound`；`WorkflowApprovalService.ConflictException`（409 语义）与 `ForbiddenException`（403 语义）均为该类的静态内部类 ✓ |
| `approval-center.html` | `canApproveDoc` 定义 `:366`；`v-if="canApproveDoc"` 三处 —— `:30` 文档管理按钮、`:126` doc Tab、`:204` flow Tab；`if (canApproveDoc) loadDocPending();` 在 `:835`；`loadDocPending` 内 `AuthClient.apiFetch('/api/approvals', { headers: authHeaders() })` 不传 role ✓ |
| `index.html` | `:129` `👤 用户` 按钮（`v-if="role === 'admin'"`）；`:250` 起是 `currentTab === 'user'` 的 tab 容器，`</div>` 收尾；`:135` 附近上传按钮用 `role !== 'viewer'` 判断 ✓ |
| `VendorAssetsTest` | classpath 读静态资源的既有范式（`new ClassPathResource("static/vendor/...")`）⇒ `ApprovalCenterUiGuardTest` 用 `ClassPathResource("templates/approval-center.html")` 同法 ✓ |
| `SecurityUser` | `@Getter` + **全参构造器，零 setter**：`(userId, tenantId, tenantIds, username, password, role, enabled)`，构造器内 `role.toUpperCase()` ⇒ **role 传 null 抛 NPE**。测试认证主体只能 `new SecurityUser(...)`，`WorkflowApprovalServiceTest:81` 的 `authAs` 即该写法 ✓ |
| `index.html` 请求封装 | 该页**没有** `authHeaders()`，统一用 `apiRequest(url, options)`（`:728`，内部注入 `X-Tenant-Id` + Bearer，**直接返回已解析 json**，无 `res.ok`）；`role` 是 `ref`（`:662`）⇒ 脚本内必须 `role.value`；`onMounted:2015`；Element Plus 走 `element-plus.full.min.js`（`:10`，含 `el-transfer`）✓ |
| `approval-center.html` 请求封装 | 与 `index.html` 相反：该页有 `authHeaders(extra):390` + `AuthClient.apiFetch`（返回 `Response`，用 `res.ok`），`loadDocPending:594` 内即此写法 ⇒ 两页**不可互相抄** ✓ |
| `MapperScan` | `CompanyRagApplication:36` 已含 `com.company.rag.workflow.domain.repository` ⇒ 新 Mapper 放该包即自动装配 ✓ |
| `deploy-log.md` | 最后一条 `### Git Push #48` ⇒ 本次为 `#49` ✓ |

### 0.1 与 spec 的三处实现级订正（实施时按本节，不回改 spec）

1. **V11/V12 用 `%1$I`，`ApproverGroupDdl` 用 `%1$s`**（对齐 `WorkflowDdl`/`V7` 各自现状），故守卫**不能整串比对**。采纳 `WorkflowDdlTest` 既有口径：比对「不含 schema 的片段」（列定义、`_approver_group_name ON`、policy 名、`TO company_rag_app`）+ 分别断言两侧的索引名模板/渲染结果。
2. **`ApproverGroupDdl` 不提供 `buildDrop`**：spec 未要求，`WorkflowDdl.buildCheckpointDrop` 的存在理由是 saver 测试重建，本表无该需求。
3. **门禁不新增 Service 类**：spec v1 伪代码曾写作 `memberService.isMember(...)`，spec v1.1 §4.1 已同步为 `memberMapper.countMembership(...)`。分组 Service 按 §3.4 落在 `web`，而门禁在 `workflow` —— 若引入 Service 会形成 `workflow → web` 反向依赖（违反 R1）。**实现直接依赖 `workflow` 模块内的 `ApproverGroupMemberMapper`**，语义等价，依赖方向合法。

---

## Task 1：DDL 红灯 —— 只加守卫测试，不改任何实现

**改动文件**
- 新建 `company-rag-common/src/test/java/com/company/rag/common/constant/ApproverGroupDdlTest.java`
- 修改 `company-rag-common/src/test/java/com/company/rag/common/constant/WorkflowDdlTest.java`（追加 2 例）

### 1.1 `ApproverGroupDdlTest`（全文）

```java
package com.company.rag.common.constant;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审批分组两表 DDL 的机器守卫（spec §7 第一行）。
 *
 * <p>口径沿用 {@link WorkflowDdlTest}：V11 用 {@code %1$I}、{@link ApproverGroupDdl} 用 {@code %1$s}
 * （两者各自对齐 V7 与 WorkflowDdl 的现状模板），渲染结果相同但原文不同，
 * 故只比对「不含 schema 的片段」，另对索引名模板做双侧断言锁死前缀一致。</p>
 */
class ApproverGroupDdlTest {

    /** 与 WorkflowDdlTest.PLACEHOLDER 同式：渲染后不得残留任何 %s / %1$s */
    private static final Pattern PLACEHOLDER = Pattern.compile("%(?:\\d+\\$)?s");

    private static final List<String> GROUP_COLUMNS = List.of(
            "id BIGSERIAL PRIMARY KEY",
            "tenant_id BIGINT NOT NULL",
            "name VARCHAR(64) NOT NULL",
            "created_at TIMESTAMP DEFAULT now()",
            "updated_at TIMESTAMP DEFAULT now()");

    private static final List<String> MEMBER_COLUMNS = List.of(
            "id BIGSERIAL PRIMARY KEY",
            "tenant_id BIGINT NOT NULL",
            "group_id BIGINT NOT NULL",
            "user_id BIGINT NOT NULL",
            "created_at TIMESTAMP DEFAULT now()");

    private static String readClasspath(String path) throws Exception {
        try (InputStream in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void build_createsBothTablesInGivenSchema() {
        String ddl = ApproverGroupDdl.build("tenant_a");
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.approver_group ("));
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.approver_group_member ("));
        for (String col : GROUP_COLUMNS) {
            assertTrue(ddl.contains(col), "approver_group 缺列定义：" + col);
        }
        for (String col : MEMBER_COLUMNS) {
            assertTrue(ddl.contains(col), "approver_group_member 缺列定义：" + col);
        }
    }

    @Test
    void build_indexesAreSchemaPrefixedAndIdempotent() {
        String ddl = ApproverGroupDdl.build("tenant_a");
        // 索引名 schema 内唯一：不带前缀会跨租户 schema 撞名（第二个租户建表必失败）
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_a_approver_group_name "
                + "ON tenant_a.approver_group (name)"));
        assertTrue(ddl.contains("CREATE INDEX IF NOT EXISTS idx_tenant_a_approver_group_mem_gid "
                + "ON tenant_a.approver_group_member (group_id)"));
        assertTrue(ddl.contains("CREATE INDEX IF NOT EXISTS idx_tenant_a_approver_group_mem_uid "
                + "ON tenant_a.approver_group_member (user_id)"));
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_a_approver_group_mem_uniq "
                + "ON tenant_a.approver_group_member (group_id, user_id)"));
        assertFalse(ddl.contains("CREATE INDEX idx_"), "存在无 IF NOT EXISTS 的 CREATE INDEX");
        assertFalse(ddl.contains("CREATE UNIQUE INDEX idx_"), "存在无 IF NOT EXISTS 的 CREATE UNIQUE INDEX");
    }

    /** spec §3.3 断言②：DDL 必须自带 RLS + GRANT，否则新建租户得到「表建好但 app 无权限」的半残 schema。 */
    @Test
    void build_carriesOwnRlsPolicyAndGrants() {
        String ddl = ApproverGroupDdl.build("tenant_a");
        for (String table : List.of("approver_group", "approver_group_member")) {
            assertTrue(ddl.contains("ALTER TABLE tenant_a." + table + " ENABLE ROW LEVEL SECURITY"), table);
            assertTrue(ddl.contains("ALTER TABLE tenant_a." + table + " FORCE ROW LEVEL SECURITY"), table);
            assertTrue(ddl.contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a." + table
                    + " TO company_rag_app"), table);
            assertTrue(ddl.contains("GRANT USAGE, SELECT ON SEQUENCE tenant_a." + table
                    + "_id_seq TO company_rag_app"), table);
        }
        assertTrue(ddl.contains("DROP POLICY IF EXISTS tenant_isolation_approver_group "
                + "ON tenant_a.approver_group"));
        assertTrue(ddl.contains("CREATE POLICY tenant_isolation_approver_group ON tenant_a.approver_group"));
        assertTrue(ddl.contains("DROP POLICY IF EXISTS tenant_isolation_approver_group_member "
                + "ON tenant_a.approver_group_member"));
        assertTrue(ddl.contains("CREATE POLICY tenant_isolation_approver_group_member "
                + "ON tenant_a.approver_group_member"));
        // policy 条件必须走 current_tenant_id()，与其它租户表同构（禁止硬编码租户）
        assertTrue(ddl.contains("USING (tenant_id = current_tenant_id())"));
        assertTrue(ddl.contains("WITH CHECK (tenant_id = current_tenant_id())"));
    }

    @Test
    void build_leavesNoUnrenderedPlaceholder() {
        Matcher matcher = PLACEHOLDER.matcher(ApproverGroupDdl.build("tenant_abc_123"));
        assertFalse(matcher.find(), "模板存在未渲染的占位符");
    }

    @Test
    void v11MigrationCoversSameColumnsIndexesPoliciesAndGrants() throws Exception {
        String v11 = readClasspath("migrations/V11__approver_group.sql");
        for (String col : GROUP_COLUMNS) {
            assertTrue(v11.contains(col), "V11 缺 approver_group 列定义：" + col);
        }
        for (String col : MEMBER_COLUMNS) {
            assertTrue(v11.contains(col), "V11 缺 approver_group_member 列定义：" + col);
        }
        // 索引名模板与 DDL 类必须同前缀，否则两条路径各建一套索引
        for (String suffix : List.of("_approver_group_name", "_approver_group_mem_gid",
                "_approver_group_mem_uid", "_approver_group_mem_uniq")) {
            assertTrue(v11.contains("idx_%1$s" + suffix), "V11 索引名模板缺前缀写法：" + suffix);
            assertTrue(ApproverGroupDdl.build("tenant_a").contains("idx_tenant_a" + suffix),
                    "ApproverGroupDdl 索引名与 V11 不同源：" + suffix);
        }
        assertTrue(v11.contains("tenant_isolation_approver_group"));
        assertTrue(v11.contains("tenant_isolation_approver_group_member"));
        assertTrue(v11.contains("TO company_rag_app"));
        // 存量租户遍历：与 V7 同款 schemata 枚举，漏掉则老租户永远没有这两张表
        assertTrue(v11.contains("WHERE schema_name LIKE 'tenant_%'"));
        assertFalse(v11.contains("%s"), "V11 存在未带位置参数的裸 %s 占位符");
    }

    @Test
    void initSqlArchiveContainsBothTables() throws Exception {
        String initSql = readClasspath("init.sql");
        assertTrue(initSql.contains("CREATE TABLE IF NOT EXISTS approver_group ("),
                "sql/init.sql 缺 approver_group 结构存档");
        assertTrue(initSql.contains("CREATE TABLE IF NOT EXISTS approver_group_member ("),
                "sql/init.sql 缺 approver_group_member 结构存档");
        assertTrue(initSql.contains("tenant_isolation_approver_group"));
    }
}
```

### 1.2 `WorkflowDdlTest` 追加 2 例（放在 `initSqlAndV7MigrationContainEveryTemplateColumn` 之后）

```java
    /** spec §3.3 断言①：锁死「新建租户 CREATE 路径」含新列/新约束、且不再带 approver_role NOT NULL。 */
    @Test
    void build_approvalTaskTargetColumnsMatchSharedConstantsAndDropNotNull() {
        String ddl = WorkflowDdl.build("tenant_a");
        assertTrue(ddl.contains(WorkflowDdl.APPROVER_GROUP_ID_COLUMN),
                "workflow_approval_task 缺分组列（路径 A 回退）：" + WorkflowDdl.APPROVER_GROUP_ID_COLUMN);
        assertFalse(ddl.contains("approver_role VARCHAR(64) NOT NULL"),
                "approver_role 仍是 NOT NULL：只配 group 的节点无法建单");
        // 约束名与 CHECK 表达式必须来自共享常量：名字不一致会让 V12 的 DROP CONSTRAINT 打空、
        // 同一张表叠出两条 CHECK，此后改名/删除只命中其一
        assertTrue(ddl.contains("CONSTRAINT " + WorkflowDdl.APPROVER_TARGET_CONSTRAINT
                + " CHECK (" + WorkflowDdl.APPROVER_TARGET_CHECK + ")"),
                "CREATE TABLE 段的 CHECK 未引用共享常量，与 V12 存在漂移风险");
        // 存量租户走 ALTER 路径：CREATE TABLE 对已建表是 no-op，两列/约束必须各自补一段
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task ADD COLUMN IF NOT EXISTS "
                + WorkflowDdl.APPROVER_GROUP_ID_COLUMN));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task "
                + "ALTER COLUMN approver_role DROP NOT NULL"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task "
                + "DROP CONSTRAINT IF EXISTS " + WorkflowDdl.APPROVER_TARGET_CONSTRAINT));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_approval_task ADD CONSTRAINT "
                + WorkflowDdl.APPROVER_TARGET_CONSTRAINT + " CHECK ("
                + WorkflowDdl.APPROVER_TARGET_CHECK + ")"));
    }

    /** V12 与 init.sql 的结构存档必须与共享常量逐字一致（spec §3.2：禁止另写一份字面量）。 */
    @Test
    void v12MigrationAndInitSqlReuseTheSharedColumnAndConstraintLiterals() throws Exception {
        String v12 = readClasspath("migrations/V12__approval_task_group.sql");
        String initSql = readClasspath("init.sql");
        for (String literal : List.of(WorkflowDdl.APPROVER_GROUP_ID_COLUMN,
                WorkflowDdl.APPROVER_TARGET_CONSTRAINT, WorkflowDdl.APPROVER_TARGET_CHECK)) {
            assertTrue(v12.contains(literal), "V12 缺共享字面量：" + literal);
            assertTrue(initSql.contains(literal), "sql/init.sql 缺共享字面量：" + literal);
        }
        assertTrue(v12.contains("ALTER COLUMN approver_role DROP NOT NULL"));
        assertTrue(v12.contains("DROP CONSTRAINT IF EXISTS " + WorkflowDdl.APPROVER_TARGET_CONSTRAINT),
                "V12 缺 DROP CONSTRAINT：ADD CONSTRAINT 无 IF NOT EXISTS，重放必失败");
        assertFalse(v12.contains("approver_role VARCHAR(64) NOT NULL"), "V12 不应再声明 NOT NULL");
        assertFalse(v12.contains("%s"), "V12 存在未带位置参数的裸 %s 占位符");
    }
```

**两处必须遵守的该文件既有约定**（否则编译失败）：
- 上述两例内的 `List.of(...)` 全部改写为 **`java.util.List.of(...)`** —— 该文件通篇用全限定名（`:77`/`:169`/`:176`），**没有** `import java.util.List`，不要为新增用例补 import。
- `readClasspath(String)` 是该文件 `:180` 已有的私有静态方法，直接调用，**不要重复定义**。

### 1.3 红灯执行

```bash
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
mvn -o -pl company-rag-common -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='ApproverGroupDdlTest,WorkflowDdlTest' -Dsurefire.failIfNoSpecifiedTests=false
```

**预期红灯（编译期失败，非断言失败）**：`cannot find symbol: variable ApproverGroupDdl`、`cannot find symbol: variable APPROVER_GROUP_ID_COLUMN`。如实记录 `BUILD FAILURE` 与首条 `ERROR` 原文。

---

## Task 2：DDL 绿灯 —— 常量类 + 两个迁移文件 + init.sql 存档

### 2.1 新建 `company-rag-common/src/main/java/com/company/rag/common/constant/ApproverGroupDdl.java`

```java
package com.company.rag.common.constant;

/**
 * 审批分组两张表的 DDL 单一来源（spec §3.1 / §3.4）。
 *
 * <p>存在理由与 {@link WorkflowDdl} 完全同款：两张表既要在<b>新建租户</b>时由
 * {@code TenantServiceImpl.createTenantSchema} 创建，也要在<b>存量租户</b>启动时由
 * bootstrap 的兜底 runner 补齐，DBA 手工通道（{@code sql/migrations/V11__approver_group.sql}）
 * 是第三份。两处各写一份必然漂移，故模板集中在此，调用方只渲染 schema。</p>
 *
 * <p>模板内占位全部为索引式 {@code %1$s} 且都等于同一 schemaName，切勿改成普通 {@code %s}
 * 多参展开（只会填第一个，其余残留导致 MissingFormatArgumentException）。</p>
 *
 * <p><b>自带 RLS 与 GRANT 是硬要求</b>：{@code createTenantSchema} 自己的 rlsSql/grantSql
 * 只覆盖 rag_document/doc_chunk/rag_session/rag_session_meta 四张表，不含任何工作流与分组表。
 * 漏写会得到「表建好但 company_rag_app 无权限」的半残租户。</p>
 */
public final class ApproverGroupDdl {

    private ApproverGroupDdl() {
        // 工具类，禁止实例化
    }

    private static final String TEMPLATE = """
            CREATE TABLE IF NOT EXISTS %1$s.approver_group (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                name VARCHAR(64) NOT NULL,
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            );
            CREATE TABLE IF NOT EXISTS %1$s.approver_group_member (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                group_id BIGINT NOT NULL,
                user_id BIGINT NOT NULL,
                created_at TIMESTAMP DEFAULT now()
            );
            -- name 唯一索引建在租户 schema 内 ⇒ 天然只在本租户唯一（两个租户都能有「财务组」）
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_name ON %1$s.approver_group (name);
            CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_gid ON %1$s.approver_group_member (group_id);
            CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uid ON %1$s.approver_group_member (user_id);
            -- 防同一用户重复入组（服务层亦校验，双保险）
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uniq ON %1$s.approver_group_member (group_id, user_id);
            ALTER TABLE %1$s.approver_group ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.approver_group FORCE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.approver_group_member ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.approver_group_member FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_approver_group ON %1$s.approver_group;
            CREATE POLICY tenant_isolation_approver_group ON %1$s.approver_group
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            DROP POLICY IF EXISTS tenant_isolation_approver_group_member ON %1$s.approver_group_member;
            CREATE POLICY tenant_isolation_approver_group_member ON %1$s.approver_group_member
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.approver_group TO company_rag_app;
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.approver_group_member TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.approver_group_id_seq TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.approver_group_member_id_seq TO company_rag_app;
            """;

    /**
     * 生成指定租户 schema 下审批分组两表的完整 DDL（建表 + 4 索引 + RLS + policy + GRANT）。
     *
     * @param schemaName 目标 schema（须已通过正则白名单校验后才可调用）
     * @return 可直接经 {@code jdbcTemplate.execute(...)} 执行的 DDL 文本
     */
    public static String build(String schemaName) {
        return String.format(TEMPLATE, schemaName);
    }
}
```

### 2.2 修改 `WorkflowDdl`

**三处改动，顺序不能颠倒**（Java 禁止 static 初始化块前向引用）：

1. 在 `private WorkflowDdl() {}` 之后、`CHECKPOINT_TEMPLATE` 之前插入共享常量：

```java
    /**
     * 审批目标分组列（spec §3.2）。与 V12 的 {@code ADD COLUMN} 共用同一份字面量。
     *
     * <p>声明位置必须在 {@link #TEMPLATE} 之前：TEMPLATE 以字符串拼接引用这三个常量，
     * 放在其后会触发 illegal forward reference 编译错误。</p>
     */
    public static final String APPROVER_GROUP_ID_COLUMN = "approver_group_id BIGINT NULL";

    /** 审批目标约束名。名字不一致会让 V12 的 DROP CONSTRAINT 打空、同一张表叠出两条 CHECK。 */
    public static final String APPROVER_TARGET_CONSTRAINT = "chk_wf_appr_target";

    /** 审批目标 CHECK：二者恰居其一。approver_role 可空后，这是 fail-open 的唯一 DB 层防线（P2）。 */
    public static final String APPROVER_TARGET_CHECK =
            "((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1)";
```

2. `TEMPLATE` 内 `workflow_approval_task` 建表段（`:98-110`）改为（`approver_role` 去 NOT NULL、增列、表尾加 CONSTRAINT；该段整体由 text block 拆成「前半 text block + 常量 + 后半 text block」拼接）：

```java
            CREATE TABLE IF NOT EXISTS %1$s.workflow_approval_task (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                instance_id BIGINT NOT NULL,
                node_id VARCHAR(128) NOT NULL,
                approver_role VARCHAR(64) NULL,
                """ + APPROVER_GROUP_ID_COLUMN + """,
                status VARCHAR(32) NOT NULL,
                payload_json TEXT,
                decision_reason VARCHAR(512) NULL,
                document_id BIGINT NULL,
                decided_at TIMESTAMP,
                created_at TIMESTAMP DEFAULT now(),
                CONSTRAINT """ + APPROVER_TARGET_CONSTRAINT + """ CHECK (""" + APPROVER_TARGET_CHECK + """)
            );
```

> 注意：`created_at TIMESTAMP DEFAULT now()` 后面**必须补逗号**（原文件该行后直接跟 `)`）。

3. `TEMPLATE` 尾部，`GRANT USAGE, SELECT ON SEQUENCE %1$s.workflow_definition_id_seq TO company_rag_app;` 之后、`""" + CHECKPOINT_TEMPLATE` 之前，插入存量租户 ALTER 段：

```java
            -- 审批目标列与约束（spec §3.2 路径 B）：上面的 CREATE TABLE 对存量租户是 no-op，
            -- 新列与 CHECK 必须各自补一段，否则老 schema 建 group 单直接撞 42703。
            -- ADD CONSTRAINT 无 IF NOT EXISTS，靠前置 DROP 保证启动 runner 每次重放幂等
            -- （对齐本文件 DROP POLICY IF EXISTS 的处理）。
            ALTER TABLE %1$s.workflow_approval_task ADD COLUMN IF NOT EXISTS """ + APPROVER_GROUP_ID_COLUMN + """;
            ALTER TABLE %1$s.workflow_approval_task ALTER COLUMN approver_role DROP NOT NULL;
            ALTER TABLE %1$s.workflow_approval_task DROP CONSTRAINT IF EXISTS """ + APPROVER_TARGET_CONSTRAINT + """;
            ALTER TABLE %1$s.workflow_approval_task ADD CONSTRAINT """ + APPROVER_TARGET_CONSTRAINT
            + """ CHECK (""" + APPROVER_TARGET_CHECK + """);
```

4. 类 javadoc 末段追加一句：`<p>审批目标（approver_role / approver_group_id）的列定义与 CHECK 以三个 public 常量为唯一来源，新建租户 CREATE 段、存量租户 ALTER 段与 {@code sql/migrations/V12__approval_task_group.sql} 三处共用。</p>`

### 2.3 新建 `sql/migrations/V11__approver_group.sql`

```sql
-- ================================================
-- 审批分组（approver_group / approver_group_member）- 数据库迁移 V11
-- 目的：
--   为每个租户 schema 创建审批分组两表（含 4 个索引 + RLS + policy + GRANT），
--   使业务人员能用「财务组」这类业务名配置审批人，而不是只能填 admin/user/viewer。
-- 日期：2026-12-03
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径有两条：① 新建租户 TenantServiceImpl.createTenantSchema；
--   ② 存量租户启动 runner SchemaMigrationConfig.migrateApproverGroupTables。
--   但 production 以非属主 company_rag_app 启动时，DDL 会因 must be owner 被降级为 warn，
--   结构不会落地 —— 因此【生产环境必须由 DBA 以 superuser 手动执行本文件与 V12】，
--   否则分组接口会报 relation does not exist（spec §8 P5）。
--
-- 结构单一来源：company-rag-common 模块 constant.ApproverGroupDdl
--   （由 ApproverGroupDdlTest.v11MigrationCoversSameColumnsIndexesPoliciesAndGrants 机器守卫）。
-- CREATE ... IF NOT EXISTS / DROP POLICY IF EXISTS 保证重复执行幂等。
-- ================================================

DO $$
DECLARE
    schema_record RECORD;
BEGIN
    FOR schema_record IN
        SELECT schema_name
        FROM information_schema.schemata
        WHERE schema_name LIKE 'tenant_%'
    LOOP
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.approver_group (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                name VARCHAR(64) NOT NULL,
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            )', schema_record.schema_name);
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.approver_group_member (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                group_id BIGINT NOT NULL,
                user_id BIGINT NOT NULL,
                created_at TIMESTAMP DEFAULT now()
            )', schema_record.schema_name);
        EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_name ON %1$I.approver_group (name)', schema_record.schema_name);
        EXECUTE format('CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_gid ON %1$I.approver_group_member (group_id)', schema_record.schema_name);
        EXECUTE format('CREATE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uid ON %1$I.approver_group_member (user_id)', schema_record.schema_name);
        EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uniq ON %1$I.approver_group_member (group_id, user_id)', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group_member ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.approver_group_member FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_approver_group ON %1$I.approver_group', schema_record.schema_name);
        EXECUTE format('CREATE POLICY tenant_isolation_approver_group ON %1$I.approver_group FOR ALL TO company_rag_app USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())', schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_approver_group_member ON %1$I.approver_group_member', schema_record.schema_name);
        EXECUTE format('CREATE POLICY tenant_isolation_approver_group_member ON %1$I.approver_group_member FOR ALL TO company_rag_app USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())', schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.approver_group TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.approver_group_member TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.approver_group_id_seq TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.approver_group_member_id_seq TO company_rag_app', schema_record.schema_name);
    END LOOP;
END $$;
```

### 2.4 新建 `sql/migrations/V12__approval_task_group.sql`

```sql
-- ================================================
-- 审批任务表增加分组归属（approver_group_id）- 数据库迁移 V12
-- 目的：
--   1. workflow_approval_task 增加 approver_group_id 列
--   2. approver_role 放开 NOT NULL（分组任务的 role 为 NULL）
--   3. 增加 chk_wf_appr_target：二者恰居其一
-- 日期：2026-12-03
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径：新建租户由 WorkflowDdl.TEMPLATE 的 CREATE 段直接建出新结构；
--   存量租户由 SchemaMigrationConfig.migrateWorkflowTables 重放 TEMPLATE 的 ALTER 段补齐。
--   生产以非属主启动时同上，需 DBA 以 superuser 手工执行（spec §8 P5）。
--
-- 列定义 / 约束名 / CHECK 表达式单一来源：
--   WorkflowDdl.APPROVER_GROUP_ID_COLUMN / APPROVER_TARGET_CONSTRAINT / APPROVER_TARGET_CHECK
--   （由 WorkflowDdlTest.v12MigrationAndInitSqlReuseTheSharedColumnAndConstraintLiterals 守卫）。
--   三处字面量必须逐字一致：DROP CONSTRAINT 只认同名约束，名字漂移会在同一张表叠出两条 CHECK。
--
-- 对存量数据成立：所有历史行 approver_role 非空、approver_group_id 为新列默认 NULL，
--   包括 approver_role='manager' 那批（spec §1.3 已知不一致，本次不修）。
-- ================================================

DO $$
DECLARE
    schema_record RECORD;
BEGIN
    FOR schema_record IN
        SELECT schema_name
        FROM information_schema.schemata
        WHERE schema_name LIKE 'tenant_%'
    LOOP
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task ADD COLUMN IF NOT EXISTS approver_group_id BIGINT NULL', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task ALTER COLUMN approver_role DROP NOT NULL', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task DROP CONSTRAINT IF EXISTS chk_wf_appr_target', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_approval_task ADD CONSTRAINT chk_wf_appr_target CHECK ((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1)', schema_record.schema_name);
    END LOOP;
END $$;
```

> 若 V11/V12 存在「先 DROP 旧约束再 ADD」的重入需求，本文件已具备；若存量表历史上没有该约束，`DROP CONSTRAINT IF EXISTS` 为 no-op。

### 2.5 修改 `sql/init.sql`

1. `workflow_approval_task` 建表段（`:172-184`）：`approver_role VARCHAR(64) NOT NULL` → `approver_role VARCHAR(64) NULL`；其后加一行 `approver_group_id BIGINT NULL,`；`created_at TIMESTAMP DEFAULT now()` 后补逗号并追加 `CONSTRAINT chk_wf_appr_target CHECK ((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1)`。
2. 在该段 `CREATE UNIQUE INDEX idx_wf_task_pending_doc ...` 之后追加存量 ALTER 四行（与 `WorkflowDdl` 尾部逐字一致，但表名不带 schema 前缀，对齐 `init.sql` 内 `ALTER TABLE workflow_instance ADD COLUMN IF NOT EXISTS ...` 的既有写法）：

```sql
ALTER TABLE workflow_approval_task ADD COLUMN IF NOT EXISTS approver_group_id BIGINT NULL;
ALTER TABLE workflow_approval_task ALTER COLUMN approver_role DROP NOT NULL;
ALTER TABLE workflow_approval_task DROP CONSTRAINT IF EXISTS chk_wf_appr_target;
ALTER TABLE workflow_approval_task ADD CONSTRAINT chk_wf_appr_target CHECK ((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1);
```

3. 在 `workflow_definition` 存档段之后（`:235` `GRANT USAGE, SELECT ON SEQUENCE workflow_definition_id_seq ...` 下一行）追加分组两表存档，内容与 `ApproverGroupDdl.TEMPLATE` 逐字一致但**表名不带 schema 前缀**，并在段首加一行注释 `-- 审批分组两表（单一 DDL 源：constant.ApproverGroupDdl，逐字段一致）`。索引名去掉 `idx_%1$s_` 前缀写为 `idx_approver_group_name` / `idx_approver_group_mem_gid` / `idx_approver_group_mem_uid` / `idx_approver_group_mem_uniq`（对齐 `init.sql` 内 `idx_wf_def_graph_id` 的无前缀惯例）。

### 2.6 绿灯执行

```bash
mvn -o -pl company-rag-common -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='ApproverGroupDdlTest,WorkflowDdlTest' -Dsurefire.failIfNoSpecifiedTests=false
```

**预期**：`BUILD SUCCESS`；`Tests run` 中 `ApproverGroupDdlTest` 6 例全绿、`WorkflowDdlTest` 原有用例（含新增 2 例）全绿。若 `build_isIdempotentReplaySafe` 因 `CREATE TABLE IF NOT EXISTS` 计数变化而红，说明 TEMPLATE 误增删了建表语句 —— 分组两表不在 `WorkflowDdl` 内，计数应仍为 5。

---

## Task 3：新建租户路径接入（spec §3.3 路径 A，必做）

**改动文件**
- `company-rag-tenant/src/test/java/com/company/rag/tenant/service/impl/TenantServiceImplSchemaTest.java`（先红）
- `company-rag-tenant/src/main/java/com/company/rag/tenant/service/impl/TenantServiceImpl.java`

### 3.1 先加两条测试（红灯）

```java
    @Test
    void approverGroupTableSql_containsBothTablesWithRlsAndGrants() {
        String sql = service.buildApproverGroupTableSql("tenant_abc");
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS tenant_abc.approver_group ("));
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS tenant_abc.approver_group_member ("));
        // createTenantSchema 自身的 rlsSql/grantSql 不覆盖分组表：DDL 不自带就是半残租户
        assertTrue(sql.contains("tenant_isolation_approver_group"));
        assertTrue(sql.contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_abc.approver_group_member TO company_rag_app"));
        assertTrue(sql.contains("approver_group_member_id_seq"));
    }

    @Test
    void approverGroupTableSql_rejectsIllegalSchemaName() {
        // schema 名会拼进 DDL，白名单校验必须与 buildWorkflowTableSql 同档（防御性重复校验）
        assertThrows(BizException.class, () -> service.buildApproverGroupTableSql("bad; DROP TABLE x"));
        assertThrows(BizException.class, () -> service.buildApproverGroupTableSql(null));
    }
```

需补 import：`static org.junit.jupiter.api.Assertions.assertThrows;`、`com.company.rag.common.exception.BizException;`。

```bash
mvn -o -pl company-rag-tenant -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='TenantServiceImplSchemaTest' -Dsurefire.failIfNoSpecifiedTests=false
```
预期：`cannot find symbol: method buildApproverGroupTableSql`。

### 3.2 实现

1. `TenantServiceImpl` 新增方法（紧邻 `buildWorkflowTableSql:352`，同款写法）：

```java
    /**
     * 组装新建租户 schema 的审批分组两表 DDL（spec §3.3 路径 A）。
     *
     * <p>必须在此接入而非只靠启动 runner：runner 是 ApplicationRunner，仅启动时执行，
     * 运行中新建的租户要等下次重启才补齐，期间建分组审批单会直接撞 42703。
     * 依赖合法：ApproverGroupDdl 在 common，tenant 的内部依赖白名单只有 common。</p>
     */
    String buildApproverGroupTableSql(String schemaName) {
        if (schemaName == null || !schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
            throw new BizException("非法Schema名称: " + schemaName);
        }
        return ApproverGroupDdl.build(schemaName);
    }
```

2. `createTenantSchema` 内，紧邻 `jdbcTemplate.execute(buildWorkflowTableSql(schemaName));`（`:79`）之后插入：

```java
        // 2.2 审批分组两表（spec §3.3 路径 A）：与 workflow 表同为「租户内业务表」，
        //     走租户 schema 才能吃到 RLS 且让分组名只在本租户唯一。
        //     缺表的后果是分组接口与分组审批单全报 relation does not exist。
        jdbcTemplate.execute(buildApproverGroupTableSql(schemaName));
```

3. 补 import `com.company.rag.common.constant.ApproverGroupDdl;`（与既有 `EvalRegressionReportDdl` import 同区）。

### 3.3 绿灯

```bash
mvn -o -pl company-rag-tenant -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='TenantServiceImplSchemaTest,TenantServiceImplAuditTest' -Dsurefire.failIfNoSpecifiedTests=false
bash scripts/check-module-deps.sh
```
预期：全绿 + 门禁末行通过（`tenant` 仍只依赖 `common`）。

---

## Task 4：存量租户启动 runner

**改动文件**：`company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/SchemaMigrationConfig.java`

在 `migrateWorkflowTables()`（`:405-419`）之后新增，策略与 workflow runner 逐格相同（`CONTINUE / DOWNGRADE / PROPAGATE`，理由一致：缺表只影响该租户，权限不足降级 warn）：

```java
    /**
     * 存量租户补齐审批分组两表（spec §3.3 表第 2 行）。
     *
     * <p>分组两表此前只在新建租户时创建（TenantServiceImpl.buildApproverGroupTableSql），
     * 存量租户点分组管理会直接 relation does not exist。与 workflow runner 同款：
     * DDL 单一来源 ApproverGroupDdl，非属主时降级 warn 并由 DBA 手工补 V11（spec §8 P5）。</p>
     *
     * <p>workflow_approval_task 的新列不在本 runner：它属于 workflow 表自身结构，
     * 由 migrateWorkflowTables 重放 WorkflowDdl 的 ALTER 段负责，两者不重复建同一张表。</p>
     */
    @Bean
    public ApplicationRunner migrateApproverGroupTables() {
        return args -> {
            log.info("开始执行 approver_group 表迁移...");
            Result result = runMigration(new Spec("approver_group", CONTINUE, DOWNGRADE, PROPAGATE),
                    wholeDdlAction(ApproverGroupDdl::build),
                    Reporters.of(
                            downgradeFailureReporter(
                                    "Schema [{}] 的审批分组表迁移跳过（无表属主 DDL 权限，需 DBA 以 superuser 执行 V11）：{}",
                                    "Schema [{}] 的审批分组表迁移失败：{}"),
                            e -> { }));
            log.info("approver_group 表迁移完成：处理 {} 个 schema", result.processed());
        };
    }
```

补 import `com.company.rag.common.constant.ApproverGroupDdl;`。

### 4.1 runner 覆盖测试（对齐该文件既有的「每 runner 3 例」惯例）

`company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/SchemaMigrationRunnerCoverageTest.java` 内，`#9 publish_status 回填` 三例之后、`// ---- 辅助` 分隔线（`:555`）之前追加 `#10 approver_group` 三例（既有 runner 段落编号到 `#9`，无 `#4`），逐字复用该文件既有 helper `stubSchemas` / `captureExecutedAfterFailure` / `countLogs`：

```java
    // ---------------------------------------------------------------- #10 approver_group

    @Test
    void approverGroup_executesSingleSourceDdlVerbatim() {
        stubSchemas(List.of("tenant_a"));
        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);

        assertDoesNotThrow(() -> config.migrateApproverGroupTables().run(null));

        // 单一 DDL 源：与新建租户共用 ApproverGroupDdl，不得另抄一份。
        // 整串必须含 RLS + GRANT —— 缺了就是「表建好但 company_rag_app 无权限」的半残租户。
        verify(jdbcTemplate).execute(executed.capture());
        String ddl = executed.getValue();
        assertThat(ddl).isEqualTo(ApproverGroupDdl.build("tenant_a"));
        assertThat(ddl).contains("FORCE ROW LEVEL SECURITY");
        assertThat(ddl).contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a.approver_group_member TO company_rag_app");
    }

    @Test
    void approverGroup_illegalSchemaName_isSkipped() {
        stubSchemas(List.of("tenant_bad; DROP TABLE x"));

        assertDoesNotThrow(() -> config.migrateApproverGroupTables().run(null));

        verify(jdbcTemplate, never()).execute(anyString());
        assertThat(countLogs(Level.WARN, "跳过非法 schema 名")).isEqualTo(1);
    }

    @Test
    void approverGroup_ownerPrivilegeError_warnsWithDbaGuidance() {
        stubSchemas(List.of("tenant_first", "tenant_second"));
        failExecuteOn("tenant_first.", new RuntimeException("must be owner of table approver_group"));
        List<String> executed = captureExecutedAfterFailure("tenant_first.");

        assertDoesNotThrow(() -> config.migrateApproverGroupTables().run(null));

        assertThat(executed).anyMatch(sql -> sql.contains("tenant_second."));
        // P5 的运维指引（需 DBA 以 superuser 执行 V11）是本 runner 独有日志内容，不得丢失
        assertThat(countLogs(Level.WARN, "DBA")).isEqualTo(1);
        assertThat(countLogs(Level.ERROR, null)).isZero();
    }
```

需补 import `com.company.rag.common.constant.ApproverGroupDdl;`（该文件已 import `EvalRegressionReportDdl` / `WorkflowDdl`，同区）。同时把类注释「共 24 条」改为「共 27 条」。

**验证**：

```bash
mvn -o -pl company-rag-bootstrap -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='SchemaMigrationRunnerCoverageTest' -Dsurefire.failIfNoSpecifiedTests=false
```
预期：先红（`cannot find symbol: method migrateApproverGroupTables`）→ 实现后全绿（原 24 例 + 新 3 例）。

---

## Task 5：实体与 Mapper（`company-rag-workflow`）

### 5.1 新建 `domain/model/ApproverGroup.java`

```java
package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审批分组（租户 schema 内表，组名只在本租户唯一）。
 *
 * <p>不携带任何角色语义（spec §1.4）：门禁只看分组归属，不看 {@code sys_user.role}。</p>
 */
@Data
@TableName("approver_group")
public class ApproverGroup {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long tenantId;
    private String name;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 列表页展示用，由 selectListWithMemberCount 的子查询填充，非表列。 */
    @TableField(exist = false)
    private Long memberCount;
}
```

### 5.2 新建 `domain/model/ApproverGroupMember.java`

```java
package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 审批分组成员行。同一 (group_id, user_id) 由唯一索引兜住重复。 */
@Data
@TableName("approver_group_member")
public class ApproverGroupMember {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long tenantId;
    private Long groupId;
    private Long userId;
    private LocalDateTime createdAt;
}
```

### 5.3 新建 `domain/repository/ApproverGroupMapper.java`

```java
package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.ApproverGroup;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 审批分组表 Mapper。
 *
 * <p>表名不带 schema 前缀：{@code search_path} 由 {@code TenantSchemaInterceptor} 按当前租户注入。
 * 本 Mapper <b>不在</b> {@code SYSTEM_MODE_MAPPERS} 白名单内 —— 无 TenantContext 时拦截器直接抛
 * {@code IllegalStateException} 拒绝执行（fail-closed 发生在拦截器层，表现为 500），
 * 这是刻意设计：不允许用「表不存在」掩盖上下文丢失。业务代码严禁 catch 该异常转 403。</p>
 */
@Mapper
public interface ApproverGroupMapper extends BaseMapper<ApproverGroup> {

    /** 本租户分组列表（含成员数）。RLS + MP 租户条件双重收敛，不写 tenant_id 也读不到他租户行。 */
    @Select("SELECT g.id, g.tenant_id, g.name, g.created_at, g.updated_at, "
            + "(SELECT COUNT(*) FROM approver_group_member m WHERE m.group_id = g.id) AS member_count "
            + "FROM approver_group g ORDER BY g.name")
    List<ApproverGroup> selectListWithMemberCount();

    /** 同名查重（服务层提前查，回可读文案而非裸的约束冲突）。 */
    @Select("SELECT g.* FROM approver_group g WHERE g.name = #{name} LIMIT 1")
    ApproverGroup selectByName(@Param("name") String name);
}
```

> **所有手写 SQL 的这两张表必须带表别名（已统一为 `g`/`m`/`t`）**：`TenantMyBatisPlusConfig:42-52` 的 `ignoreTable` 只豁免 `sys_tenant`/`sys_user`/`sys_user_tenant_rel`/`audit_log`，故 `TenantLineInnerInterceptor` 会给 `approver_group`/`approver_group_member`/`workflow_approval_task` 的**每一处表引用（含子查询内）**自动追加 `tenant_id = <当前租户>`。带别名时它生成 `m.tenant_id = 1`，是 RLS 之外的第二层收敛（期望行为）；SQL 内已显式写的 `t.tenant_id = #{tenantId}` 会与之重复但无害。
>
> 由此推论两条口径：① `countMembership` 里额外写的 `current_tenant_id()` 是第三层（DB 会话级），三层互不替代；② JOIN 的 `public.sys_user` / `public.sys_user_tenant_rel` 在豁免名单内，**不会**被追加租户条件 —— 这正是 `assertUsersBelongToTenant` 必须在服务层显式校验 `sys_user_tenant_rel` 的原因（P4 不能指望插件代劳）。

### 5.4 新建 `domain/repository/ApproverGroupMemberMapper.java`

```java
package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.ApproverGroupMember;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 审批分组成员 Mapper。
 *
 * <p>{@link #countMembership} 是审批门禁的唯一归属判定入口（spec §4.1），三条口径缺一不可：</p>
 * <ol>
 *   <li>只走当前租户 schema 下的两张分组表（RLS 生效），<b>禁止</b>跨 search_path 直查或先查 public 再回落；</li>
 *   <li>SQL 内再带 {@code tenant_id = current_tenant_id()}（RLS 之外的纵深防御，对齐 approve 的 assertOwned 口径）。
 *       加重因素：{@code approver_group.id} 是各 schema 独立的 BIGSERIAL，
 *       <b>不同租户天然存在同 id 的不同分组</b>，查询语义必须保证「id=7 永远按当前租户解释」；</li>
 *   <li>联查 {@code public.sys_user_tenant_rel} 做一次读时租户归属（spec §8 P7）：
 *       用户被移出租户后成员行仍在，不联查就退化成「幽灵成员」。</li>
 * </ol>
 */
@Mapper
public interface ApproverGroupMemberMapper extends BaseMapper<ApproverGroupMember> {

    long MEMBERSHIP_NONE = 0L;

    @Select("SELECT COUNT(*) FROM approver_group_member m "
            + "JOIN approver_group g ON g.id = m.group_id "
            + "JOIN public.sys_user_tenant_rel r ON r.user_id = m.user_id AND r.tenant_id = m.tenant_id "
            + "WHERE m.group_id = #{groupId} AND m.user_id = #{userId} "
            + "AND m.tenant_id = current_tenant_id() AND g.tenant_id = current_tenant_id()")
    long countMembership(@Param("groupId") Long groupId, @Param("userId") Long userId);

    /** 成员列表：带用户名与角色，供管理页展示（P3：viewer 标灰由前端按 role 判定）。 */
    @Select("SELECT u.id AS user_id, u.username, u.display_name, u.role "
            + "FROM approver_group_member m "
            + "JOIN public.sys_user u ON u.id = m.user_id "
            + "WHERE m.group_id = #{groupId} ORDER BY u.username")
    List<Map<String, Object>> selectMemberViews(@Param("groupId") Long groupId);

    @Delete("DELETE FROM approver_group_member WHERE group_id = #{groupId}")
    int deleteByGroupId(@Param("groupId") Long groupId);

    /**
     * 待办可见性过滤（spec §4.3）：分组任务要求当前用户是成员，角色任务不受影响。
     *
     * <p>用 EXISTS 而非 JOIN：语义自明且不依赖 {@code UNIQUE(group_id, user_id)} 索引继续存在
     * （JOIN 会把该唯一索引变成隐式前提，索引一旦被改动就静默产生重复行）。</p>
     *
     * <p>保持与改造前 {@code LambdaQueryWrapper} 完全相同的 tenantId + status + 可选 role 三条件，
     * <b>不补分页、不补排序</b>（现状即全量返回，超范围）。</p>
     */
    @Select("<script>SELECT t.* FROM workflow_approval_task t "
            + "WHERE t.tenant_id = #{tenantId} AND t.status = 'PENDING'"
            + "<if test=\"role != null\"> AND t.approver_role = #{role}</if>"
            + "<if test=\"groupId != null\"> AND t.approver_group_id = #{groupId}</if>"
            + " AND (t.approver_group_id IS NULL OR EXISTS ("
            + "SELECT 1 FROM approver_group_member m WHERE m.group_id = t.approver_group_id "
            + "AND m.user_id = #{currentUserId}))</script>")
    List<com.company.rag.workflow.domain.model.WorkflowApprovalTask> selectPendingVisibleTo(
            @Param("tenantId") Long tenantId,
            @Param("role") String role,
            @Param("groupId") Long groupId,
            @Param("currentUserId") Long currentUserId);
}
```

> 别名口径见 §5.3 末尾说明（`selectPendingVisibleTo` 的 `t` / `m` 即据此）。`<script>` 动态标签是必要的：`role`/`groupId` 可选，工程未启用 MP 分页插件，与 `WorkflowApprovalTaskMapper` 已有的手写 `@Select` 同款写法。

### 5.5 `WorkflowApprovalTask` 增字段

在 `private String approverRole;` 之后插入：

```java
    /** 审批目标分组 ID（与 approverRole 恰居其一，由 chk_wf_appr_target 强制；NULL 表示角色任务） */
    private Long approverGroupId;
```

### 5.6 验证

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test-compile
```
预期 `BUILD SUCCESS`（本 Task 无新测试，行为测试在 Task 8/9/10）。

---

## Task 6：DSL 共享常量 + 校验规则 3 改写（先红后绿）

### 6.1 新建 `dsl/DslConfigKeys.java`

三个使用点（校验侧、编译侧、web 侧删组反查）必须共用一份键名，禁止各写字面量 `"approverGroup"`。

```java
package com.company.rag.workflow.dsl;

/**
 * DSL 节点 config 的共享键名。
 *
 * <p>存在理由：同一键名有三个使用点 —— {@code GraphSpecValidator}（保存期校验）、
 * {@code JsonGraphCompiler}（编译期读取）、{@code ApproverGroupService}（删组反查 spec_json）。
 * 三处各写字面量时，改一处即静默失联（校验放行、编译读不到、反查漏报）。</p>
 *
 * <p>{@code web → workflow} 依赖合法（{@code check-module-deps.sh} 白名单），故 web 侧可直接引用。</p>
 */
public final class DslConfigKeys {

    private DslConfigKeys() {
    }

    /** interrupt 节点的审批角色（历史方式，取值域是权限角色 admin/user/viewer） */
    public static final String CONFIG_APPROVER_ROLE = "approverRole";

    /** interrupt 节点的审批分组 ID（推荐方式，存 id 不存名：改名不断链，spec §4.2） */
    public static final String CONFIG_APPROVER_GROUP = "approverGroup";

    /** 审批节点类型 */
    public static final String TYPE_INTERRUPT = "interrupt";
}
```

### 6.2 `GraphSpecValidatorTest` 补 5 例（4 红 + 1 防回归）

沿用该文件现有 helper `n(...)` / `e(...)` / `errors(...)` 与「serial 图」骨架：

```java
    /** 只配分组：分组方案下的正常形态，必须通过（spec §4.2 规则 3 改写） */
    @Test
    void interruptWithApproverGroupOnlyPasses() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverGroup", 7)),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null)))).isEmpty();
    }

    /** 只配角色：回归锁，存量定义与内置图行为不得因新规则被打破 */
    @Test
    void interruptWithApproverRoleOnlyStillPasses() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverRole", "manager")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null)))).isEmpty();
    }

    /** 两个都不配：approver_role 可空后，这一档从「被 NOT NULL 挡住」变成「必须靠校验器挡住」 */
    @Test
    void interruptWithoutAnyTargetRejected() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("note", "只写了备注")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("g").contains("approverGroup"));
    }

    /** 两个都配：对应 V12 的 chk_wf_appr_target，保存期即拦截，不留到建单期撞约束 */
    @Test
    void interruptWithBothTargetsRejected() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverRole", "manager", "approverGroup", 7)),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("g"));
    }

    /** 空串与空白同样算「没配」：否则 config 里一个空字符串就能绕过 fail-closed 意图 */
    @Test
    void interruptWithBlankTargetsRejected() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverRole", "   ")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("g").contains("approverGroup"));
    }
```

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='GraphSpecValidatorTest' -Dsurefire.failIfNoSpecifiedTests=false
```
预期红灯 4 例（取证时逐个贴失败消息）：
- `interruptWithApproverGroupOnlyPasses` —— 现规则要求必须有 approverRole，只配分组会被拒；
- `interruptWithoutAnyTargetRejected` —— 现文案只含 `approverRole`，不含 `approverGroup`；
- `interruptWithBothTargetsRejected` —— 现规则见 role 存在即放行，`errors` 为空；
- `interruptWithBlankTargetsRejected` —— 现规则只查 role 空白，报错文案不含 `approverGroup`。

绿灯 1 例：`interruptWithApproverRoleOnlyStillPasses`（回归锁，现规则本就放行，新旧实现都必须绿）。

### 6.3 `GraphSpecValidator` 实现

1. 删除 `private static final String CONFIG_APPROVER_ROLE = "approverRole";`（`:25`）与 `TYPE_INTERRUPT`（`:21`），改用 `DslConfigKeys` 静态导入（`import static com.company.rag.workflow.dsl.DslConfigKeys.*;` 或全限定引用，取该文件现有风格 —— 该文件无静态导入，故用 `DslConfigKeys.TYPE_INTERRUPT` / `DslConfigKeys.CONFIG_APPROVER_ROLE` 全限定写法，需把 `:21` 的 `TYPE_INTERRUPT` 全部引用点一并替换，共 `:140`、`:225`、`:288`）。
2. `checkInterruptNodes` 整体替换为：

```java
    /**
     * 规则 3：interrupt 节点必须声明 approverRole 与 approverGroup 中的<b>恰好一个</b>。
     *
     * <p>两者都为空 → 拒绝：审批任务无人可领（原 fail-closed 意图）。{@code approver_role} 可空后
     * 该意图比之前更重要 —— 正因为列可空了，「两个都没配」才从「被 NOT NULL 挡住」变成「必须靠本校验挡」。</p>
     *
     * <p>两者都非空 → 拒绝：对应 V12 的 {@code chk_wf_appr_target}，保存期即拦截，
     * 不留到建单期撞 DB 约束。本校验器保持零 DB 依赖，分组 id 的存在性校验在
     * {@code WorkflowDefinitionService} 的保存流程里单独一步（spec §4.2）。</p>
     */
    private void checkInterruptNodes(List<NodeSpec> nodes, List<String> errors) {
        for (NodeSpec node : nodes) {
            if (node == null || !DslConfigKeys.TYPE_INTERRUPT.equals(node.type())) {
                continue;
            }
            boolean hasRole = isPresent(config(node).get(DslConfigKeys.CONFIG_APPROVER_ROLE));
            boolean hasGroup = isPresent(config(node).get(DslConfigKeys.CONFIG_APPROVER_GROUP));
            if (!hasRole && !hasGroup) {
                errors.add("节点 " + node.id() + " 是 interrupt 节点但既缺少 " + DslConfigKeys.CONFIG_APPROVER_ROLE
                        + " 也缺少 " + DslConfigKeys.CONFIG_APPROVER_GROUP + "，审批任务将无法指派审批人");
            } else if (hasRole && hasGroup) {
                errors.add("节点 " + node.id() + " 是 interrupt 节点但同时声明了 "
                        + DslConfigKeys.CONFIG_APPROVER_ROLE + " 与 " + DslConfigKeys.CONFIG_APPROVER_GROUP
                        + "，审批目标只能二选一");
            }
        }
    }

    /** 「配了」的判据：非 null 且非空白。空串/纯空格算没配，否则一个空字符串就能绕过 fail-closed。 */
    private static boolean isPresent(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }
```

### 6.4 绿灯

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='GraphSpecValidatorTest,JsonGraphCompilerTest' -Dsurefire.failIfNoSpecifiedTests=false
```
预期：新增 5 例全绿 + `interruptWithoutApproverRoleRejected`（现有例，config 只有 `note`）仍绿 + `JsonGraphCompilerTest` 全绿。

---

## Task 7：编译侧与 registry 透传分组

### 7.1 `WorkflowGraphRegistry.GraphDef` 新增默认方法

在 `nodeRoles()` 默认方法之后插入（默认空 Map，不破坏任何内置图实现）。该文件已有 `import java.util.Map;`（`:16`），直接用简名，与相邻 `nodeRoles()` 同款写法：

```java
        /**
         * interrupt 节点 → 审批分组 id。默认空 Map：内置 Java 图不配分组，
         * 走 {@link #nodeRoles()} 原路径，行为逐字不变（spec G5）。
         */
        default Map<String, Long> nodeApproverGroups() {
            return Map.of();
        }
```

### 7.2 `WorkflowGraphRegistry` 新增 `approverGroupOf`

紧邻 `approverRoleOf`（`:73-84`）之后，**语义与 `approverRoleOf` 的关键差异：缺省返回 `null` 而非 `"manager"`**（缺省值必须能表达「没配」，否则只配 group 的节点会被填成幽灵角色）：

```java
    /**
     * interrupt 节点的审批分组 id；未配置返回 {@code null}（表示该节点走角色审批）。
     *
     * <p>与 {@link #approverRoleOf} 的缺省语义<b>刻意不同</b>：后者缺省返回 {@code "manager"}
     * （已知不一致，spec §1.3 本次不修），本方法必须能表达「没配分组」，
     * 否则建单侧无法判定该走哪个分支。查找顺序与 approverRoleOf 一致：内置 defs → 租户级 def。</p>
     */
    public Long approverGroupOf(String graphId, String nodeId) {
        GraphDef def = defs.get(graphId);
        if (def == null) {
            Long tenantId = TenantContext.getTenantId();
            if (tenantId != null) {
                def = tenantDefs.get(cacheKey(graphId, tenantId));
            }
        }
        if (def == null) {
            return null;
        }
        return def.nodeApproverGroups().get(nodeId);
    }
```

### 7.3 `JsonGraphCompiler`

1. 删除 `CONFIG_APPROVER_ROLE:37` 与 `TYPE_INTERRUPT:36` 两个 private 常量声明，引用点（`:76`、`:79`）改为 `DslConfigKeys.*`；`DEFAULT_APPROVER_ROLE:38` **保留**（P8：漏配仍落入 `manager` 的现状本次不修）。
2. `compile` 内 `Map<String, String> roles = new LinkedHashMap<>();` 之后加 `Map<String, Long> groups = new LinkedHashMap<>();`。
3. interrupt 分支（`:76-80`）替换为：

```java
            if (DslConfigKeys.TYPE_INTERRUPT.equals(node.type())) {
                interrupts.add(node.id());
                Long groupId = asGroupId(config(node).get(DslConfigKeys.CONFIG_APPROVER_GROUP));
                if (groupId != null) {
                    // 只配分组：roles 不放该节点，建单侧据此走分组分支（先 group 后 role）
                    groups.put(node.id(), groupId);
                } else {
                    roles.put(node.id(), String.valueOf(
                            config(node).getOrDefault(DslConfigKeys.CONFIG_APPROVER_ROLE, DEFAULT_APPROVER_ROLE)));
                }
            }
```

4. 匿名 `GraphDef` 内 `nodeRoles()` override 之后加：

```java
            @Override
            public Map<String, Long> nodeApproverGroups() {
                return groups;
            }
```

5. 类内新增私有工具（config 里的数字经 Jackson 反序列化可能是 `Integer`/`Long`/`String`，必须统一成 `Long`）：

```java
    /**
     * 把 config.approverGroup 归一成 Long。
     *
     * <p>JSON 数字会反序列化成 Integer 或 Long，前端也可能把 id 传成字符串，
     * 直接 cast 会 ClassCastException；无法解析按「未配置」处理（保存期已由
     * WorkflowDefinitionService 做过存在性校验，此处只兜历史脏数据）。</p>
     */
    private static Long asGroupId(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
```

### 7.4 补 `JsonGraphCompilerTest` 用例（正常 + 边界）

沿用该文件已有的 `node(id, type, config)` / `edge(id, source, target, handle)` 私有静态 helper（`:44`/`:48`）与已有的 `compiler` 字段（`:34`），**不要新建第二套装配代码**。节点 id 沿用该文件惯例 `gate_1`。追加三例（放 `collectsInterruptNodesIntoInterruptBeforeAndRoles` 之后）：

```java
    /** 只配 group 的节点绝不能进 nodeRoles：否则建单会被填成幽灵角色 manager，触发分支歧义 */
    @Test
    void interruptWithApproverGroup_compilesToGroupNotRole() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("gate_1", "interrupt", Map.of("approverGroup", 7)),
                        node("end_1", "end", Map.of("outputVariable", "gate_1_output"))),
                List.of(
                        edge("e1", "start_1", "gate_1", null),
                        edge("e2", "gate_1", "end_1", null)));

        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-group", spec);

        assertThat(def.interruptBeforeNodes()).containsExactly("gate_1");
        assertThat(def.nodeApproverGroups()).containsExactly(java.util.Map.entry("gate_1", 7L));
        assertThat(def.nodeRoles()).doesNotContainKey("gate_1");
    }

    /** 回归：只配 role 时 nodeApproverGroups 必须为空，内置/存量定义行为不变 */
    @Test
    void interruptWithoutGroup_fallsBackToRoleMapOnly() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("gate_1", "interrupt", Map.of("approverRole", "manager")),
                        node("end_1", "end", Map.of("outputVariable", "gate_1_output"))),
                List.of(
                        edge("e1", "start_1", "gate_1", null),
                        edge("e2", "gate_1", "end_1", null)));

        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-role", spec);

        assertThat(def.nodeApproverGroups()).isEmpty();
        assertThat(def.nodeRoles()).containsEntry("gate_1", "manager");
    }

    /** 前端把 id 传成 "7" 时不能 ClassCastException，也不能静默丢成 role 分支 */
    @Test
    void interruptWithGroupIdAsJsonString_isNormalizedToLong() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("gate_1", "interrupt", Map.of("approverGroup", "7")),
                        node("end_1", "end", Map.of("outputVariable", "gate_1_output"))),
                List.of(
                        edge("e1", "start_1", "gate_1", null),
                        edge("e2", "gate_1", "end_1", null)));

        assertThat(compiler.compile("wf-str", spec).nodeApproverGroups())
                .containsEntry("gate_1", 7L);
    }
```

`java.util.Map.entry` 用全限定写法（该文件已 `import java.util.Map`，但沿用其「新增类型优先全限定」的现状；若实施时确认该文件已 `import java.util.Map` 且无冲突，改写为 `Map.entry` 亦可）。

### 7.5 验证

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='JsonGraphCompilerTest,GraphSpecValidatorTest' -Dsurefire.failIfNoSpecifiedTests=false
```

---

## Task 8：建单侧「先 group 后 role」

### 8.1 `WorkflowApprovalService.createTask` 增参

6 参版签名改为 7 参（新增 `Long approverGroupId`，位置紧跟 `role`），整体替换为：

```java
    /**
     * 创建审批单。
     *
     * @param role            审批角色（角色任务用；分组任务传 null）
     * @param approverGroupId 审批分组 ID（分组任务用；角色任务传 null）。两者恰居其一由
     *                        {@code chk_wf_appr_target} 在 DB 层强制，建单侧的「先 group 后 role」
     *                        保证不会同时非空。
     * @param documentId      关联业务文档 ID（发布审批场景由图状态透传，通用流程传 null）
     */
    public Long createTask(Long instanceId, String nodeId, String role, Long approverGroupId,
                           com.alibaba.cloud.ai.graph.action.InterruptionMetadata im, Long tenantId,
                           Long documentId) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setTenantId(tenantId);
        t.setInstanceId(instanceId);
        t.setNodeId(nodeId);
        t.setApproverRole(role);
        t.setApproverGroupId(approverGroupId);
        t.setStatus("PENDING");
        t.setDocumentId(documentId);
        // payload 只放结构化业务字段：原实现裸存 im.toString()，前端列表无法渲染
        t.setPayloadJson(documentId != null ? "{\"documentId\":" + documentId + "}"
                : (im != null ? im.toString() : null));
        t.setCreatedAt(LocalDateTime.now());
        mapper.insert(t);
        return t.getId();
    }
```

5 参委托版（`:61-64`）改为：`return createTask(instanceId, nodeId, role, null, im, tenantId, null);`

### 8.2 `WorkflowInstanceService` 两处调用点

`:131`（start）与 `:165`（resume）改为同一段逻辑，**判定顺序固定为先 group 后 role**：

```java
                // 审批目标二选一，判定顺序固定（spec §4.2）：先取分组，非空即完全跳过 approverRoleOf。
                // 顺序颠倒会让 approverRoleOf 的 manager 缺省值把只配 group 的节点填上幽灵角色，
                // 既让 DB 的 chk_wf_appr_target 拒收，也让门禁分支歧义。
                Long approverGroupId = registry.approverGroupOf(graphId, node);
                String approverRole = approverGroupId == null
                        ? registry.approverRoleOf(graphId, node) : null;
                Long taskId = approvalService.createTask(instanceId, node, approverRole, approverGroupId,
                        im, tenantId, asLong(init.get("documentId")));
```

`resume` 处同款，把 `graphId` 换成 `inst.getGraphId()`、`instanceId` 换成 `inst.getId()`、`updates.get("documentId")`。

### 8.3 新增回归测试（放 `WorkflowApprovalServiceTest`，复用其 `newService` / `authAs` helper）

```java
    /** 只配分组的节点：role 必须留 NULL，否则 DB 的 chk_wf_appr_target 会拒收且门禁分支歧义 */
    @Test
    void createTask_withGroupId_leavesRoleNull() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        when(mapper.insert(any(WorkflowApprovalTask.class))).thenAnswer(inv -> {
            inv.getArgument(0, WorkflowApprovalTask.class).setId(99L);
            return 1;
        });
        WorkflowApprovalService svc = newService(mapper, mock(WorkflowInstanceService.class));

        Long id = svc.createTask(1L, "g", null, 7L, null, CURRENT_TENANT, null);

        ArgumentCaptor<WorkflowApprovalTask> cap = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper).insert(cap.capture());
        assertEquals(99L, id);
        assertEquals(7L, cap.getValue().getApproverGroupId());
        assertNull(cap.getValue().getApproverRole(), "只配 group 的单绝不能带上角色");
    }

    /** 回归锁：5 参委托版必须把 groupId 传成 null，存量角色建单路径逐字不变 */
    @Test
    void createTask_fiveArgOverload_leavesGroupIdNull() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowApprovalService svc = newService(mapper, mock(WorkflowInstanceService.class));

        svc.createTask(1L, "g", "manager", null, CURRENT_TENANT);

        ArgumentCaptor<WorkflowApprovalTask> cap = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper).insert(cap.capture());
        assertNull(cap.getValue().getApproverGroupId());
        assertEquals("manager", cap.getValue().getApproverRole());
    }
```

需补 import（该文件若无）：`org.mockito.ArgumentCaptor`、`static org.junit.jupiter.api.Assertions.assertNull`。

> `newService(mapper, instance)` 是该测试类 `:45` 已有的私有 helper，Task 9 会给它补上第 5 个构造参数，本 Task 直接复用即可。

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='WorkflowApprovalServiceTest' -Dsurefire.failIfNoSpecifiedTests=false
```
预期：`createTask_withGroupId_leavesRoleNull` 先红（编译期 `createTask` 无 7 参重载）。绿灯后本类全绿。

> 本 Task 只改 `createTask` 的方法签名，**不改构造签名**，故 6 个 `new WorkflowApprovalService(...)` 测试构造点不受影响；`createTask` 的全仓调用点仅 `WorkflowInstanceService:131`/`:165` 两处（已核实），无测试直接调用。

---

## Task 9：门禁二分支（权限级变更，先红后绿）

### 9.1 `WorkflowApprovalService` 构造增参 + 门禁改造

1. 构造签名改为 5 参，新增 `ApproverGroupMemberMapper groupMemberMapper`（放最后），字段同名 final：

```java
    /** 分组归属判定（spec §4.1）。直接依赖 Mapper 而非 Service：分组 Service 按 §3.4 落在 web，
     *  若引入会形成 workflow → web 的反向依赖，违反铁律 R1。 */
    private final ApproverGroupMemberMapper groupMemberMapper;

    public WorkflowApprovalService(WorkflowApprovalTaskMapper mapper,
                                   WorkflowInstanceMapper instanceMapper,
                                   WorkflowDefinitionMapper definitionMapper,
                                   ApplicationEventPublisher publisher,
                                   ApproverGroupMemberMapper groupMemberMapper) {
        this.mapper = mapper;
        this.instanceMapper = instanceMapper;
        this.definitionMapper = definitionMapper;
        this.publisher = publisher;
        this.groupMemberMapper = groupMemberMapper;
    }
```

2. **6 个构造点同步补第 5 参**（`mock(ApproverGroupMemberMapper.class)` 或真实 mapper）：
   - `WorkflowApprovalServiceTest:46`、`WorkflowApprovalDecisionTest:74`、`ApprovalHistoryQueryTest:45`、`WorkflowApprovalServiceResumeEventTest:97`（均为测试 mock）
   - `JsonGraphWorkflowIT:272`、`WorkflowInfraIntegrationIT:134`（IT 手动装配，补真实 mapper；**不新增 IT 用例**，只让既有 IT 保持可编译）

3. `assertCanApprove` 整体替换（原 role 分支**逐字保留**，只在前面加分组分支）：

```java
    /**
     * 审批门禁（fail-closed）：分组任务看分组归属，其余看角色。
     *
     * <p>分支选择<b>只看 approver_group_id 是否为空，不看角色是否为空</b>（spec §4.1-1）。
     * 分组分支内「分组不存在」「分组属他租户」「成员关系不成立」「当前用户 id 为空」四者一律 403，
     * <b>绝不回落到角色分支</b>（§4.1-2）。分组分支不给 admin 开后门：平台 admin 非成员同样 403，
     * 与角色分支的 ADMIN 放行语义<b>刻意不同</b>（§4.2：无超管兜底，解卡只能靠数据修复或后续改派）。</p>
     *
     * <p>无 TenantContext 的线程不在本方法语义内：{@code TenantSchemaInterceptor} 对本 Mapper
     * （非系统模式）直接抛 {@code IllegalStateException}，fail-closed 发生在拦截器层（表现为 500）。
     * <b>严禁在此 catch 该异常转 403</b>，否则会把上下文丢失的真实故障洗成权限拒绝。</p>
     */
    private void assertCanApprove(WorkflowApprovalTask t) {
        if (t.getApproverGroupId() != null) {
            Long userId = UserContext.getCurrentUserId();
            if (userId == null) {
                // 分组分支依赖的是 user id，与下面的 role 前置校验是两回事，必须独立校验（§4.1-6）
                throw new ForbiddenException("no authenticated user id in context");
            }
            if (groupMemberMapper.countMembership(t.getApproverGroupId(), userId)
                    <= ApproverGroupMemberMapper.MEMBERSHIP_NONE) {
                throw new ForbiddenException("非该审批分组人员或分组不存在，无权审批：groupId="
                        + t.getApproverGroupId());
            }
            return;
        }
        String current = UserContext.getCurrentUserRole();
        if (current == null || current.isBlank()) {
            throw new ForbiddenException("no authenticated role in context");
        }
        String need = t.getApproverRole();
        if (need != null && !need.isBlank()
                && !need.equalsIgnoreCase(current) && !"ADMIN".equalsIgnoreCase(current)) {
            throw new ForbiddenException("role '" + current + "' not allowed to approve task requiring '" + need + "'");
        }
    }
```

补 import：`com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;`、`com.company.rag.common.security.UserContext;`（后者该文件应已 import）。

### 9.2 新建 `WorkflowApprovalGroupGateTest`（红灯先行）

```java
package com.company.rag.workflow.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 分组归属门禁（spec §4.1 / §7）。三个入口 approve/reject/resumeRetry 共用 assertCanApprove，
 * 故统一用 approve 驱动；异常一律用 WorkflowApprovalService.ForbiddenException（403 语义）。
 */
class WorkflowApprovalGroupGateTest {

    private static final long TENANT = 1L;
    private static final long CURRENT_USER = 42L;
    private static final long GROUP = 7L;

    /** 纯单测无 Spring 上下文，必须手动初始化实体 TableInfo，否则 LambdaUpdateWrapper 解析列名报错
     *  （单类运行必现）。与 WorkflowApprovalServiceTest 同款写法。 */
    @BeforeAll
    static void initEntityTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                WorkflowApprovalTask.class);
    }

    private WorkflowApprovalTaskMapper taskMapper;
    private ApproverGroupMemberMapper memberMapper;
    private WorkflowInstanceService instanceService;
    private WorkflowApprovalService svc;

    private void authAs(String role, Long userId) {
        SecurityUser su = new SecurityUser(userId, TENANT, List.of(TENANT), "u" + userId, "", role, true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));
    }

    private void authWithoutUserId() {
        authAs("user", null);
    }

    private WorkflowApprovalTask groupTask() {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(100L);
        t.setInstanceId(200L);
        t.setTenantId(TENANT);
        t.setNodeId("g");
        t.setApproverGroupId(GROUP);   // role 留 NULL：分组任务
        t.setStatus("PENDING");
        return t;
    }

    private WorkflowApprovalTask roleTask(String role) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(101L);
        t.setInstanceId(201L);
        t.setTenantId(TENANT);
        t.setNodeId("g");
        t.setApproverRole(role);
        t.setStatus("PENDING");
        return t;
    }

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        TenantContext.setSchema("tenant_1");
        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        memberMapper = mock(ApproverGroupMemberMapper.class);
        instanceService = mock(WorkflowInstanceService.class);
        svc = new WorkflowApprovalService(taskMapper, mock(WorkflowInstanceMapper.class),
                mock(WorkflowDefinitionMapper.class), mock(ApplicationEventPublisher.class), memberMapper);
        // setter 注入（@Lazy @Autowired），与 WorkflowApprovalServiceTest:49 同款装配方式
        svc.setInstanceService(instanceService);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    private void givenTask(WorkflowApprovalTask t) {
        when(taskMapper.selectById(t.getId())).thenReturn(t);
        when(taskMapper.update(any(), any())).thenReturn(1);
        // resume 必须 stub：真实 resumeAndPublish 会对返回值调 r.interrupted()，
        // mock 默认返回 null 会 NPE → 被 catch → 回滚 PENDING 并抛 ResumeFailedException，
        // 「成员放行」用例就会以 ResumeFailed 而非放行告终（假红）。
        when(instanceService.resume(eq(t.getInstanceId()), any()))
                .thenReturn(WorkflowResult.completed(t.getInstanceId(), "ok"));
    }

    @Test
    void groupMemberWithUserRole_canApprove() {
        // G2 的核心：组内普通 user 能批。角色分支下这是不可能的（role 不匹配且非 ADMIN）
        authAs("user", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(1L);

        assertDoesNotThrow(() -> svc.approve(100L, true));
        verify(memberMapper).countMembership(GROUP, CURRENT_USER);
    }

    @Test
    void groupMemberWithAdminRole_alsoApprovedThroughGroupBranch() {
        // 分组分支不看 role：admin 也要靠成员关系，与角色分支的 ADMIN 放行语义刻意不同
        authAs("admin", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(1L);

        assertDoesNotThrow(() -> svc.approve(100L, true));
    }

    @Test
    void groupNonMemberWithAdminRole_rejected403NoSuperuserFallback() {
        // spec §4.2：分组分支无超管兜底 —— admin 但非成员同样 403，
        // 与角色分支的 ADMIN 放行语义刻意不同，必须留直接证据
        authAs("admin", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(0L);

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(100L, true));
        verify(taskMapper, never()).update(any(), any());
    }

    @Test
    void nonMember_rejected403AndNeverFallsBackToRoleBranch() {
        // G6：成员关系不成立 → 403，且绝不回落 role 分支
        // （若回落，role 分支的「need 为空则不比对」会让任何 USER 批掉这单 —— 正是 P2 的 fail-open）
        authAs("user", CURRENT_USER);
        WorkflowApprovalTask t = groupTask();
        givenTask(t);
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(0L);

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(100L, true));
        verify(taskMapper, never()).update(any(), any());
    }

    @Test
    void missingUserId_rejected403() {
        // §4.1-6：分组分支依赖 user id，必须独立校验，不能靠 role 前置校验兜
        authWithoutUserId();
        givenTask(groupTask());

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(100L, true));
        verify(memberMapper, never()).countMembership(anyLong(), anyLong());
    }

    @Test
    void rejectEntry_usesSameGate() {
        authAs("user", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(0L);

        assertThrows(WorkflowApprovalService.ForbiddenException.class,
                () -> svc.reject(100L, "不同意"));
    }

    @Test
    void nullGroupIdTask_stillGoesThroughRoleBranchUnchanged() {
        // G5：存量任务与内置图行为逐字不变 —— 分组 mapper 一次都不该被调用
        authAs("user", CURRENT_USER);
        givenTask(roleTask("manager"));

        // role=user、need=manager、非 ADMIN → 原 role 分支的 403，行为与改造前完全一致
        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(101L, true));
        verifyNoInteractions(memberMapper);
    }

    @Test
    void membershipSql_isScopedToCurrentTenantAndJoinsTenantRel() throws Exception {
        // 锁死 §4.1-3 纵深防御与 §8 P7 幽灵成员：这两条口径一旦丢失，测试无法从行为上发现
        String sql = Arrays.stream(ApproverGroupMemberMapper.class
                        .getMethod("countMembership", Long.class, Long.class)
                        .getAnnotation(Select.class).value())
                .collect(Collectors.joining(" "));
        assertTrue(sql.contains("current_tenant_id()"),
                "成员查询缺 tenant_id = current_tenant_id()：不同租户天然存在同 id 分组，会跨租户命中");
        assertTrue(sql.contains("public.sys_user_tenant_rel"),
                "成员查询未联查 sys_user_tenant_rel：被移出租户的用户会退化成幽灵成员");
        assertFalse(sql.contains("public.approver_group"),
                "分组表必须走当前租户 schema（不带 schema 前缀），禁止直查 public");
    }
}
```

> **`SecurityUser` 的构造方式（已核实，照抄会编译失败）**：该类（`company-rag-common/.../security/SecurityUser.java`）是 `@Getter` + **全参构造器，无任何 setter**，签名为
> `SecurityUser(Long userId, Long tenantId, List<Long> tenantIds, String username, String password, String role, boolean enabled)`，
> 且构造器内 `role.toUpperCase()` ⇒ **role 传 null 会 NPE**。因此本测试类的两个认证 helper 必须是：
>
> ```java
>     /** 与 WorkflowApprovalServiceTest:81 的 authAs 同款构造方式，只是把 userId 参数化 */
>     private void authAs(String role, Long userId) {
>         SecurityUser su = new SecurityUser(userId, TENANT, List.of(TENANT), "u" + userId, "", role, true);
>         SecurityContextHolder.getContext().setAuthentication(
>                 new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));
>     }
>
>     /** 无 user id 的主体：模拟「有角色但拿不到 id」的降级态，用于验证 §4.1-6 的独立校验 */
>     private void authWithoutUserId() {
>         authAs("user", null);   // role 必须非空，否则构造器内 toUpperCase() 抛 NPE
>     }
> ```
>
> 下文用例里的 `authAs("user", CURRENT_USER)` 与 `authWithoutUserId()` 即指这两个 helper；**不要**写成 `new SecurityUser()` + setter。

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='WorkflowApprovalGroupGateTest' -Dsurefire.failIfNoSpecifiedTests=false
```
红灯预期：编译失败（构造器 5 参不存在）或 `groupMemberWithUserRole_canApprove` 红（旧逻辑 role 分支 403）。

### 9.3 绿灯（含原 role 分支回归）

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='WorkflowApprovalGroupGateTest,WorkflowApprovalServiceTest,WorkflowApprovalDecisionTest,ApprovalHistoryQueryTest,WorkflowApprovalServiceResumeEventTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
```
**P1 判据**：`WorkflowApprovalServiceTest` 未改一行断言（只补构造第 5 参）且继续全绿 —— 该测试通过本身就是 G5（存量行为不变）的回归保障。

---

## Task 10：待办列表成员过滤（spec §4.3）

### 10.1 `WorkflowApprovalService.listPending` 改造

```java
    /**
     * 待办列表：分组任务只对「我是其成员」的人可见，角色任务行为不变（spec G4）。
     *
     * <p>过滤<b>上线即必须生效</b>：前端调本接口不传 role，分组任务 approver_role 为 NULL，
     * 若做成「仅在传了 groupId 时才过滤」，分组任务一上线就全员可见。</p>
     *
     * <p>显式传 role 时分组任务（approver_role IS NULL）会被该条件排除 —— 按角色筛选与按分组筛选
     * 语义互斥，已登记进 api-contracts.md，避免被当成漏单。</p>
     *
     * <p>保持现状语义：无分页、无排序（分页仅 history 有），不顺手补。</p>
     */
    public List<WorkflowApprovalTask> listPending(String role) {
        return listPending(role, null);
    }

    public List<WorkflowApprovalTask> listPending(String role, Long groupId) {
        Long tenantId = requireTenant();   // 无租户上下文 fail-fast，避免返回空列表掩盖装配问题
        Long userId = UserContext.getCurrentUserId();
        if (userId == null) {
            // 分组可见性依赖当前用户 id：没有 id 就无法判定成员关系，fail-closed 而非放行全量
            throw new ForbiddenException("no authenticated user id in context");
        }
        return groupMemberMapper.selectPendingVisibleTo(tenantId, role, groupId, userId);
    }
```

> 成员过滤 SQL 已在 Task 5.4 的 `selectPendingVisibleTo` 内，故 `listPending` 走 `groupMemberMapper`（该 mapper 已随 Task 9 注入，无需再加依赖）。

### 10.2 Controller 增可选参数

`company-rag-workflow/src/main/java/com/company/rag/workflow/controller/WorkflowApprovalController.java:33-36`（注意在 **workflow** 模块，不是 web）：

```java
    @GetMapping
    public List<WorkflowApprovalTask> list(@RequestParam(required = false) String role,
                                          @RequestParam(required = false) Long groupId) {
        return approvalService.listPending(role, groupId);
    }
```

（该端点现状即直接返回 `List` 而非 `R<T>`，属既有偏差，本 Task 不顺手改，改了会打断 `approval-center.html:600` 的 `data` 解析路径。）

### 10.3 新增回归测试（放 `WorkflowApprovalGroupGateTest`）

```java
    @Test
    void listPending_delegatesMemberFilterWithCurrentUserId() {
        authAs("user", CURRENT_USER);
        when(memberMapper.selectPendingVisibleTo(eq(TENANT), isNull(), isNull(), eq(CURRENT_USER)))
                .thenReturn(List.of());

        svc.listPending(null);

        verify(memberMapper).selectPendingVisibleTo(TENANT, null, null, CURRENT_USER);
    }

    @Test
    void listPending_withoutUserId_failsClosed() {
        // 没有 user id 就无法判定成员关系：返回空列表会掩盖问题，放行全量会泄露分组任务
        authWithoutUserId();   // 有角色但无 user id

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.listPending(null));
    }

    @Test
    void pendingVisibilitySql_keepsRoleTasksAndUsesExistsForMemberFilter() throws Exception {
        String sql = Arrays.stream(ApproverGroupMemberMapper.class
                        .getMethod("selectPendingVisibleTo", Long.class, String.class, Long.class, Long.class)
                        .getAnnotation(Select.class).value())
                .collect(Collectors.joining(" "));
        // 角色任务必须无条件可见，否则改造会把存量待办整片清空
        assertTrue(sql.contains("t.approver_group_id IS NULL OR"),
                "缺少 approver_group_id IS NULL 放行条件：角色任务会被过滤掉");
        // EXISTS 而非 JOIN：正确性不得依赖 UNIQUE(group_id, user_id) 索引继续存在
        assertTrue(sql.contains("EXISTS ("), "成员过滤必须用 EXISTS，JOIN 会把唯一索引变成隐式前提");
        assertTrue(sql.contains("m.group_id = t.approver_group_id"));
        assertTrue(sql.contains("m.user_id = #{currentUserId}"));
        // 改造前的三个条件必须原样保留
        assertTrue(sql.contains("t.tenant_id = #{tenantId}"));
        assertTrue(sql.contains("t.status = 'PENDING'"));
        assertTrue(sql.contains("t.approver_role = #{role}"));
    }
```

需补 import：`static org.mockito.ArgumentMatchers.isNull;`、`java.util.List;`。

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='WorkflowApprovalGroupGateTest' -Dsurefire.failIfNoSpecifiedTests=false
```

---

## Task 11：定义保存期的分组存在性校验（spec §4.2 末段）

**落点**：`WorkflowDefinitionService`，**不进** `GraphSpecValidator`（避免给纯结构校验器引入 DB 依赖）。

### 11.1 `WorkflowDefinitionServiceTest` 补 3 例（红灯）

```java
    /** 带合法 approverGroup 的定义必须能保存（规则 3 改写后的主路径） */
    @Test
    void createAcceptsInterruptNodeWithExistingApproverGroup() {
        when(groupMapper.selectById(7L)).thenReturn(group(7L, "财务组"));
        service.create(validDtoWithGroup("wf-group", "7"));
        verify(mapper).insert(any(WorkflowDefinition.class));
    }

    /** 分组已被删除后再保存：拒绝，不得静默落一个必然全员 403 的定义 */
    @Test
    void createRejectsMissingApproverGroup() {
        when(groupMapper.selectById(7L)).thenReturn(null);
        BizException ex = assertThrows(BizException.class,
                () -> service.create(validDtoWithGroup("wf-gone", "7")));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("7"), "错误文案必须给出组 id（spec §4.2）");
        verify(mapper, never()).insert(any());
    }

    /** 引用他租户分组 id：RLS 会让 selectById 查不到，必须表现为拒绝而不是静默放行 */
    @Test
    void createRejectsCrossTenantApproverGroup() {
        when(groupMapper.selectById(7L)).thenReturn(null);   // RLS 下他租户分组即「查不到」
        assertThrows(BizException.class, () -> service.create(validDtoWithGroup("wf-cross", "7")));
    }
```

`setUp` 需新增 `private ApproverGroupMapper groupMapper;` 与 `groupMapper = mock(ApproverGroupMapper.class);`，并把 `service = new WorkflowDefinitionService(mapper, validator, registry, publisher, objectMapper)` 改为 6 参（末尾加 `groupMapper`）。补两个 helper：

```java
    private static com.company.rag.workflow.domain.model.ApproverGroup group(Long id, String name) {
        var g = new com.company.rag.workflow.domain.model.ApproverGroup();
        g.setId(id);
        g.setTenantId(1L);
        g.setName(name);
        return g;
    }

    /** start → interrupt(approverGroup=groupId) → end */
    private WorkflowDefinition validDtoWithGroup(String graphId, String groupId) {
        WorkflowDefinition dto = validDto(graphId);
        dto.setSpecJson("""
                {"nodes":[{"id":"start_1","type":"start","name":"开始","config":{}},\
                {"id":"g1","type":"interrupt","name":"财务审批","config":{"approverGroup":%s}},\
                {"id":"end_1","type":"end","name":"结束","config":{"outputVariable":"g1_output"}}],\
                "edges":[{"id":"e1","source":"start_1","target":"g1"},\
                {"id":"e2","source":"g1","target":"end_1"}]}""".formatted(groupId));
        return dto;
    }
```

### 11.2 实现

1. 构造新增第 6 个 final 字段 `private final ApproverGroupMapper groupMapper;`。
2. `create` 的 `validateSpec(dto.getSpecJson());` 之后、`update` 的 `validateSpec(dto.getSpecJson());` 之后，各加一行：

```java
        // 分组 id 存在性校验单独一步：校验器保持零 DB 依赖（spec §4.2）
        validateApproverGroupsExist(dto.getSpecJson());
```

3. 新增私有方法（放在 `validateSpec` 之后）：

```java
    /**
     * 校验 spec 内所有 interrupt 节点引用的 approverGroup 在本租户真实存在。
     *
     * <p>不放进 GraphSpecValidator 的理由：那会给纯结构校验器引入 DB 依赖。
     * 查不到即拒绝 —— RLS 下他租户分组与已删分组同样表现为查不到，两者都必须拒绝：
     * 静默放行会产出一个必然全员 403 的定义，且分组分支无 admin 兜底，单子直接卡死。</p>
     */
    private void validateApproverGroupsExist(String specJson) {
        GraphSpec spec = parseSpec(specJson);
        if (spec.nodes() == null) {
            return;
        }
        for (NodeSpec node : spec.nodes()) {
            if (node == null || !DslConfigKeys.TYPE_INTERRUPT.equals(node.type())
                    || node.config() == null) {
                continue;
            }
            Object raw = node.config().get(DslConfigKeys.CONFIG_APPROVER_GROUP);
            if (raw == null || String.valueOf(raw).isBlank()) {
                continue;   // 未配分组：走角色分支，由规则 3 负责「二者恰居其一」
            }
            long groupId;
            try {
                groupId = raw instanceof Number n ? n.longValue()
                        : Long.parseLong(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new BizException(400, "节点 " + node.id() + " 的 approverGroup 不是合法的分组 id：" + raw);
            }
            if (groupMapper.selectById(groupId) == null) {
                throw new BizException(400, "审批分组不存在：id=" + groupId + "（节点 " + node.id() + "）");
            }
        }
    }
```

补 import：`com.company.rag.workflow.domain.repository.ApproverGroupMapper`、`com.company.rag.workflow.dsl.DslConfigKeys`、`com.company.rag.workflow.dsl.NodeSpec`（该文件现有 import 只有 `GraphSpec` 与 `GraphSpecValidator`，这两个必须补，否则编译失败）。

> 该类用 `@RequiredArgsConstructor`，新增 `private final ApproverGroupMapper groupMapper;`（**声明位置放在现有 5 个 final 字段之后**）即自动生成 6 参构造器；测试里的 `new WorkflowDefinitionService(...)` 参数顺序与字段声明顺序一致，`groupMapper` 在末位。

### 11.3 绿灯

```bash
mvn -o -pl company-rag-workflow -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='WorkflowDefinitionServiceTest,GraphSpecValidatorTest' -Dsurefire.failIfNoSpecifiedTests=false
```

---

## Task 12：`ApproverGroupService`（`company-rag-web`）+ 服务测试

### 12.1 新建 `com/company/rag/web/service/ApproverGroupService.java`

```java
package com.company.rag.web.service;

import com.company.rag.common.exception.BizException;
import com.company.rag.workflow.domain.model.ApproverGroup;
import com.company.rag.workflow.domain.model.ApproverGroupMember;
import com.company.rag.workflow.domain.repository.ApproverGroupMapper;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.dsl.DslConfigKeys;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import com.company.rag.tenant.model.User;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审批分组管理（spec §5）。放 web 模块的理由：需同时读 public.sys_user（tenant 模块）
 * 与租户 schema 内的分组表（workflow 模块），web → tenant/workflow 方向合法。
 *
 * <p>租户只取自 TenantContext（由 X-Tenant-Id 经拦截器写入），<b>不接受入参 tenantId</b>，
 * 与 WorkflowDefinitionService 同口径，避免越权。</p>
 */
@Service
public class ApproverGroupService {

    private static final Logger log = LoggerFactory.getLogger(ApproverGroupService.class);

    /** viewer 进不了审批接口（类级 hasAnyRole('ADMIN','USER')），入组无效，故候选人直接排除（spec P3） */
    private static final String ROLE_VIEWER = "viewer";

    private final ApproverGroupMapper groupMapper;
    private final ApproverGroupMemberMapper memberMapper;
    private final WorkflowDefinitionMapper definitionMapper;
    private final WorkflowApprovalTaskMapper taskMapper;
    private final UserMapper userMapper;
    private final UserTenantRelMapper userTenantRelMapper;
    private final ObjectMapper objectMapper;

    public ApproverGroupService(ApproverGroupMapper groupMapper,
                               ApproverGroupMemberMapper memberMapper,
                               WorkflowDefinitionMapper definitionMapper,
                               WorkflowApprovalTaskMapper taskMapper,
                               UserMapper userMapper,
                               UserTenantRelMapper userTenantRelMapper,
                               ObjectMapper objectMapper) {
        this.groupMapper = groupMapper;
        this.memberMapper = memberMapper;
        this.definitionMapper = definitionMapper;
        this.taskMapper = taskMapper;
        this.userMapper = userMapper;
        this.userTenantRelMapper = userTenantRelMapper;
        this.objectMapper = objectMapper;
    }

    /** 删组结果：A 类（定义引用，可继续删）与 B 类（PENDING 任务引用，硬拦）分开返回供前端分别展示。 */
    public record DeleteOutcome(boolean deleted, List<String> referencingDefinitions,
                                List<String> blockingPendingTasks) {
    }

    public List<ApproverGroup> list() {
        requireTenantId();
        return groupMapper.selectListWithMemberCount();
    }

    @Transactional
    public ApproverGroup create(String name) {
        Long tenantId = requireTenantId();
        String trimmed = requireName(name);
        if (groupMapper.selectByName(trimmed) != null) {
            // name 上有租户内唯一索引，提前查是为了回可读文案而非裸的约束冲突
            throw new BizException(409, "审批分组名称已存在: " + trimmed);
        }
        ApproverGroup g = new ApproverGroup();
        g.setTenantId(tenantId);
        g.setName(trimmed);
        g.setCreatedAt(LocalDateTime.now());
        g.setUpdatedAt(LocalDateTime.now());
        groupMapper.insert(g);
        return g;
    }

    /** 改名允许：id 不变即不断链（spec §5）。 */
    @Transactional
    public ApproverGroup rename(Long id, String name) {
        requireTenantId();
        ApproverGroup g = requireGroup(id);
        String trimmed = requireName(name);
        ApproverGroup sameName = groupMapper.selectByName(trimmed);
        if (sameName != null && !sameName.getId().equals(id)) {
            throw new BizException(409, "审批分组名称已存在: " + trimmed);
        }
        g.setName(trimmed);
        g.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(g);
        return g;
    }

    public List<Map<String, Object>> members(Long id) {
        requireTenantId();
        requireGroup(id);
        return memberMapper.selectMemberViews(id);
    }

    /**
     * 全量覆盖式设置成员。
     *
     * <p><b>移除后组成员不得为空</b>（spec §5 B 类派生规则）：B 类死单的真正成因是组内无任何剩余成员，
     * 只要还剩至少一个成员，任务仍可见可批，被移出者失去权限是正常语义。故只拦「清空」这一档。</p>
     */
    @Transactional
    public void setMembers(Long id, List<Long> userIds) {
        Long tenantId = requireTenantId();
        requireGroup(id);
        Set<Long> target = new LinkedHashSet<>(userIds == null ? List.of() : userIds);
        if (target.isEmpty()) {
            throw new BizException(409, "审批分组至少需保留 1 名成员：清空会让该分组的在途审批单永久无人可批");
        }
        assertUsersBelongToTenant(tenantId, target);
        assertNoViewer(target);

        memberMapper.deleteByGroupId(id);
        for (Long userId : target) {
            ApproverGroupMember m = new ApproverGroupMember();
            m.setTenantId(tenantId);
            m.setGroupId(id);
            m.setUserId(userId);
            m.setCreatedAt(LocalDateTime.now());
            memberMapper.insert(m);
        }
    }

    /**
     * 删组。B 类（PENDING 任务引用）硬拦 409，A 类（定义引用）返回清单允许删。
     *
     * <p>B 类硬拦是当前无改派能力下的最小安全解：级联删成员后这些任务 isMember 恒 false，
     * 原审批人全 403；新建同名组是新 id，救不了指向旧 id 的任务（spec §5）。</p>
     */
    @Transactional
    public DeleteOutcome delete(Long id) {
        requireTenantId();
        requireGroup(id);

        List<String> blocking = taskMapper.selectPendingGroupBlockingTasks(id).stream()
                .map(t -> "taskId=" + t.get("task_id") + "/instanceId=" + t.get("instance_id"))
                .toList();
        if (!blocking.isEmpty()) {
            throw new BizException(409, "该分组存在 " + blocking.size()
                    + " 张在途待办审批（" + String.join("、", blocking)
                    + "），删除会让这些单子永久无人可批。请先由组内成员处理完这些待办。");
        }

        List<String> referencing = referencingDefinitions(id);
        memberMapper.deleteByGroupId(id);
        groupMapper.deleteById(id);
        return new DeleteOutcome(true, referencing, List.of());
    }

    /**
     * A 类反查：本租户哪些工作流定义的 interrupt 节点引用了该分组。
     *
     * <p>限定为轻量 JSON 树遍历（读 nodes[]，过滤 type==interrupt，取 config.approverGroup），
     * <b>不做完整 DSL 编译</b>：避免删组接口背上校验器的失败语义。定义数量为本租户级，全量遍历可接受。</p>
     *
     * <p>解析失败的脏定义<b>保守计入</b>并标注解析异常 —— 无法判定不等于没引用，静默跳过会让
     * 删组把「可能仍被引用」的定义放过去，直接制造 403 卡单。</p>
     */
    public List<String> referencingDefinitions(Long groupId) {
        List<String> hits = new ArrayList<>();
        for (WorkflowDefinition def : definitionMapper.selectAllForTenant()) {
            try {
                JsonNode root = objectMapper.readTree(def.getSpecJson());
                JsonNode nodes = root.path("nodes");
                if (!nodes.isArray()) {
                    continue;
                }
                for (JsonNode node : nodes) {
                    if (DslConfigKeys.TYPE_INTERRUPT.equals(node.path("type").asText())
                            && groupId.equals(node.path("config").path(DslConfigKeys.CONFIG_APPROVER_GROUP).asLong(-1L))) {
                        hits.add("graphId=" + def.getGraphId() + "/name=" + def.getName());
                        break;
                    }
                }
            } catch (Exception e) {
                log.warn("[approver-group] spec_json 解析失败，保守计入引用清单 | graphId={} | err={}",
                        def.getGraphId(), e.toString());
                hits.add("graphId=" + def.getGraphId() + "/name=" + def.getName() + "（spec 解析异常，无法判定）");
            }
        }
        return hits;
    }

    /** 本租户可选用户（已排除 viewer，spec P3）。 */
    public List<Map<String, Object>> candidateUsers() {
        Long tenantId = requireTenantId();
        // 本无任何用户时直接短路，省掉一次 sys_user 扫描；
        // 租户归属过滤本身由 findByTenantId 的 INNER JOIN sys_user_tenant_rel 完成，无需再用手上的 id 集合二次过滤。
        Set<Long> tenantUserIds = new LinkedHashSet<>(userTenantRelMapper.findUserIdsByTenantId(tenantId));
        if (tenantUserIds.isEmpty()) {
            return List.of();
        }
        return userMapper.findByTenantId(tenantId, null).stream()
                .filter(u -> u.getId() != null && !ROLE_VIEWER.equalsIgnoreCase(u.getRole()))
                .map(u -> Map.<String, Object>of(
                        "userId", u.getId(),
                        "username", u.getUsername() == null ? "" : u.getUsername(),
                        "displayName", u.getDisplayName() == null ? "" : u.getDisplayName(),
                        "role", u.getRole() == null ? "" : u.getRole()))
                .toList();
    }

    /**
     * 写入前校验所有 userId 属本租户（spec P4）。
     *
     * <p>{@code user_id} 指向 public.sys_user，跨 schema 外键无法约束「该用户属本租户」，
     * 不校验就能把他租户用户塞进本租户分组，并在成员列表泄露其用户名。RLS 只护本 schema 行，护不住该语义。</p>
     */
    private void assertUsersBelongToTenant(Long tenantId, Set<Long> userIds) {
        Set<Long> tenantUserIds = new LinkedHashSet<>(userTenantRelMapper.findUserIdsByTenantId(tenantId));
        List<Long> foreign = userIds.stream().filter(id -> !tenantUserIds.contains(id)).toList();
        if (!foreign.isEmpty()) {
            throw new BizException(403, "以下用户不属于当前租户，不能作为审批成员: " + foreign);
        }
    }

    private void assertNoViewer(Set<Long> userIds) {
        for (Long userId : userIds) {
            User u = userMapper.selectById(userId);
            if (u != null && ROLE_VIEWER.equalsIgnoreCase(u.getRole())) {
                throw new BizException(400, "viewer 角色无法审批（审批接口类级门禁拒绝 viewer），"
                        + "不能作为审批成员: userId=" + userId);
            }
        }
    }

    private ApproverGroup requireGroup(Long id) {
        ApproverGroup g = id == null ? null : groupMapper.selectById(id);
        if (g == null) {
            // RLS 下他租户分组同样查不到 ⇒ 统一 404，不泄露他租户分组是否存在
            throw BizException.notFound("审批分组不存在: " + id);
        }
        return g;
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw new BizException("分组名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 64) {
            throw new BizException("分组名称长度不能超过 64 字符");
        }
        return trimmed;
    }

    private static Long requireTenantId() {
        Long tenantId = com.company.rag.tenant.context.TenantContext.getTenantId();
        if (tenantId == null) {
            throw new BizException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
        return tenantId;
    }
}
```

### 12.2 `WorkflowApprovalTaskMapper` 增 B 类反查

```java
    /**
     * 删组前的 B 类反查：引用该分组且仍 PENDING 的审批单（spec §5）。
     * 只返回 id 与 instance_id：删组提示需要「哪几张单卡着」，不需要整行。
     */
    @Select("SELECT id AS task_id, instance_id FROM workflow_approval_task "
            + "WHERE approver_group_id = #{groupId} AND status = 'PENDING' ORDER BY id")
    List<Map<String, Object>> selectPendingGroupBlockingTasks(@Param("groupId") Long groupId);
```

需补 `import java.util.Map;`。

### 12.3 新建 `ApproverGroupServiceTest`（正常 / 边界 / 异常三档）

```java
package com.company.rag.web.service;

import com.company.rag.common.exception.BizException;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import com.company.rag.tenant.model.User;
import com.company.rag.workflow.domain.model.ApproverGroup;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.ApproverGroupMapper;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * 审批分组服务单测（spec §7 第二行）。重点不是 CRUD 走通，而是三条安全边界：
 * 他租户用户不得入组（P4）、PENDING 引用不得删组（P6）、清空成员被拒（P6 派生）。
 */
class ApproverGroupServiceTest {

    private static final Long TENANT = 1L;
    private static final Long GROUP_ID = 7L;

    private ApproverGroupMapper groupMapper;
    private ApproverGroupMemberMapper memberMapper;
    private WorkflowDefinitionMapper definitionMapper;
    private WorkflowApprovalTaskMapper taskMapper;
    private UserMapper userMapper;
    private UserTenantRelMapper relMapper;
    private ApproverGroupService service;

    private static ApproverGroup group() {
        ApproverGroup g = new ApproverGroup();
        g.setId(GROUP_ID);
        g.setTenantId(TENANT);
        g.setName("财务组");
        return g;
    }

    private static User user(Long id, String role) {
        User u = new User();
        u.setId(id);
        u.setUsername("u" + id);
        u.setRole(role);
        u.setStatus(1);
        return u;
    }

    @BeforeEach
    void setUp() {
        groupMapper = mock(ApproverGroupMapper.class);
        memberMapper = mock(ApproverGroupMemberMapper.class);
        definitionMapper = mock(WorkflowDefinitionMapper.class);
        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        userMapper = mock(UserMapper.class);
        relMapper = mock(UserTenantRelMapper.class);
        service = new ApproverGroupService(groupMapper, memberMapper, definitionMapper,
                taskMapper, userMapper, relMapper, new ObjectMapper());
        TenantContext.setTenantId(TENANT);
        TenantContext.setSchema("tenant_1");
        when(groupMapper.selectById(GROUP_ID)).thenReturn(group());
        when(relMapper.findUserIdsByTenantId(TENANT)).thenReturn(List.of(10L, 11L));
        when(userMapper.selectById(10L)).thenReturn(user(10L, "user"));
        when(userMapper.selectById(11L)).thenReturn(user(11L, "admin"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------- 正常 ----------

    @Test
    void create_persistsTrimmedNameWithCurrentTenant() {
        when(groupMapper.selectByName("财务组")).thenReturn(null);

        ApproverGroup saved = service.create("  财务组  ");

        assertThat(saved.getName()).isEqualTo("财务组");
        assertThat(saved.getTenantId()).isEqualTo(TENANT);
        verify(groupMapper).insert(any(ApproverGroup.class));
    }

    @Test
    void rename_isAllowedWhileReferencedBecauseIdStaysStable() {
        when(groupMapper.selectByName("财务一组")).thenReturn(null);

        assertThat(service.rename(GROUP_ID, "财务一组").getName()).isEqualTo("财务一组");
    }

    @Test
    void setMembers_replacesAllRowsForGroup() {
        service.setMembers(GROUP_ID, List.of(10L, 11L));

        verify(memberMapper).deleteByGroupId(GROUP_ID);
        verify(memberMapper, times(2)).insert(any());
    }

    @Test
    void delete_withOnlyDefinitionReferences_returnsListAndDeletes() {
        // A 类可恢复：建新组、改定义指向新 id 即可，故不能硬拦
        WorkflowDefinition def = new WorkflowDefinition();
        def.setGraphId("wf-expense");
        def.setName("报销流程");
        def.setSpecJson("{\"nodes\":[{\"id\":\"g\",\"type\":\"interrupt\",\"config\":{\"approverGroup\":7}}],"
                + "\"edges\":[]}");
        when(definitionMapper.selectAllForTenant()).thenReturn(List.of(def));

        ApproverGroupService.DeleteOutcome outcome = service.delete(GROUP_ID);

        assertThat(outcome.deleted()).isTrue();
        assertThat(outcome.referencingDefinitions()).containsExactly("graphId=wf-expense/name=报销流程");
        verify(memberMapper).deleteByGroupId(GROUP_ID);
        verify(groupMapper).deleteById(GROUP_ID);
    }

    @Test
    void delete_withNoReferencesAtAll_deletesSilently() {
        when(definitionMapper.selectAllForTenant()).thenReturn(List.of());

        assertThat(service.delete(GROUP_ID).referencingDefinitions()).isEmpty();
    }

    // ---------- 边界 ----------

    @Test
    void create_duplicateName_rejected409() {
        when(groupMapper.selectByName("财务组")).thenReturn(group());

        assertThatThrownBy(() -> service.create("财务组"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已存在");
        verify(groupMapper, never()).insert(any());
    }

    @Test
    void create_blankName_rejected() {
        assertThatThrownBy(() -> service.create("   "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能为空");
    }

    @Test
    void setMembers_emptyList_rejected409AndKeepsExistingMembers() {
        // §5 B 类派生规则：清空成员 = 制造无人可批的死单
        assertThatThrownBy(() -> service.setMembers(GROUP_ID, List.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("至少需保留 1 名成员");
        verify(memberMapper, never()).deleteByGroupId(anyLong());
    }

    @Test
    void setMembers_nullList_rejected409() {
        assertThatThrownBy(() -> service.setMembers(GROUP_ID, null))
                .isInstanceOf(BizException.class);
    }

    // ---------- 异常 ----------

    @Test
    void delete_withPendingTaskReferences_hardBlocked409AndNothingDeleted() {
        when(taskMapper.selectPendingGroupBlockingTasks(GROUP_ID))
                .thenReturn(List.of(Map.of("task_id", 500L, "instance_id", 600L)));

        assertThatThrownBy(() -> service.delete(GROUP_ID))
                .isInstanceOfSatisfying(BizException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).contains("500").contains("600");
                });

        verify(groupMapper, never()).deleteById(anyLong());
        verify(memberMapper, never()).deleteByGroupId(anyLong());
    }

    @Test
    void setMembers_userFromAnotherTenant_rejected403() {
        // P4：跨 schema 外键挡不住，必须服务层校验 sys_user_tenant_rel
        assertThatThrownBy(() -> service.setMembers(GROUP_ID, List.of(99L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于当前租户");
        verify(memberMapper, never()).insert(any());
    }

    @Test
    void setMembers_viewer_rejected400() {
        // P3：viewer 连审批接口都进不去，入组无效
        when(relMapper.findUserIdsByTenantId(TENANT)).thenReturn(List.of(10L, 12L));
        when(userMapper.selectById(12L)).thenReturn(user(12L, "viewer"));

        assertThatThrownBy(() -> service.setMembers(GROUP_ID, List.of(12L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("viewer");
    }

    @Test
    void missingTenantContext_rejected() {
        TenantContext.clear();
        assertThatThrownBy(() -> service.list())
                .isInstanceOf(BizException.class)
                .hasMessageContaining("X-Tenant-Id");
    }

    @Test
    void crossTenantGroupLookup_returns404NotLeak() {
        when(groupMapper.selectById(8L)).thenReturn(null);   // RLS 下他租户分组即查不到
        assertThatThrownBy(() -> service.members(8L))
                .isInstanceOf(BizException.class)
                .isInstanceOfSatisfying(BizException.class,
                        e -> org.junit.jupiter.api.Assertions.assertEquals(404, e.getCode()));
    }

    @Test
    void unparsableSpecJson_isConservativelyCountedAsReferencing() {
        // 无法判定 ≠ 没引用：静默跳过会让删组把可能仍被引用的定义放过去
        WorkflowDefinition dirty = new WorkflowDefinition();
        dirty.setGraphId("wf-dirty");
        dirty.setName("脏定义");
        dirty.setSpecJson("{not-json");
        when(definitionMapper.selectAllForTenant()).thenReturn(List.of(dirty));

        assertThat(service.referencingDefinitions(GROUP_ID))
                .anySatisfy(item -> assertThat(item).contains("wf-dirty").contains("解析异常"));
    }

    @Test
    void candidateUsers_excludesViewer() {
        when(userMapper.findByTenantId(TENANT, null))
                .thenReturn(List.of(user(10L, "user"), user(12L, "viewer")));

        assertThat(service.candidateUsers())
                .extracting(m -> m.get("userId"))
                .containsExactly(10L);
    }
}
```

> `BizException` 只有 `getCode()`（Lombok `@Getter`）与 message 两个字段，**没有** `isInstanceOfSatisfying` 之外的 code 断言入口，且 message 里不含 "409" 字样 ⇒ 一律用上面的 `isInstanceOfSatisfying` + `getCode()` 组合断言，不要写 `hasMessageContaining("409")`（假绿）。
> `User` 是 `@Data`（有无参构造 + setter），故 `user(id, role)` helper 可直接用 setter；`UserMapper extends BaseMapper<User>` ⇒ `selectById` 可直接 stub。

```bash
mvn -o -pl company-rag-web -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='ApproverGroupServiceTest' -Dsurefire.failIfNoSpecifiedTests=false
```

---

## Task 13：`ApproverGroupController` + 契约登记

### 13.1 新建 `com/company/rag/web/controller/ApproverGroupController.java`

```java
package com.company.rag.web.controller;

import com.company.rag.common.model.R;
import com.company.rag.web.service.ApproverGroupService;
import com.company.rag.workflow.domain.model.ApproverGroup;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 审批分组管理接口（spec §5）。统一 R&lt;T&gt;（铁律 R4）。
 *
 * <p>鉴权 hasRole('ADMIN')：分组是管理动作，与 UserController 的 create/update/delete 同档。
 * 待办的读接口不在此收紧（沿用 /api/approvals 类级 hasAnyRole('ADMIN','USER')，收紧在 SQL 过滤里做）。</p>
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@RequestMapping("/api/approver-groups")
public class ApproverGroupController {

    private final ApproverGroupService service;

    public ApproverGroupController(ApproverGroupService service) {
        this.service = service;
    }

    /** 租户只取自 X-Tenant-Id（缺失 fail-fast），不接受入参 tenantId，避免越权。 */
    @GetMapping
    public R<List<ApproverGroup>> list(@RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.list());
    }

    @PostMapping
    public R<ApproverGroup> create(@RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
                                  @RequestBody Map<String, Object> body) {
        requireTenantHeader(headerTenantId);
        Object name = body == null ? null : body.get("name");
        return R.ok(service.create(name == null ? null : String.valueOf(name)));
    }

    @PutMapping("/{id}")
    public R<ApproverGroup> rename(@RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
                                  @PathVariable Long id,
                                  @RequestBody Map<String, Object> body) {
        requireTenantHeader(headerTenantId);
        Object name = body == null ? null : body.get("name");
        return R.ok(service.rename(id, name == null ? null : String.valueOf(name)));
    }

    @DeleteMapping("/{id}")
    public R<ApproverGroupService.DeleteOutcome> delete(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.delete(id));
    }

    /** A 类引用预查：前端删除二次确认前展示「哪些定义引用了它」。 */
    @GetMapping("/{id}/referencing-definitions")
    public R<List<String>> referencingDefinitions(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.referencingDefinitions(id));
    }

    @GetMapping("/{id}/members")
    public R<List<Map<String, Object>>> members(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.members(id));
    }

    @PutMapping("/{id}/members")
    public R<Void> setMembers(@RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
                             @PathVariable Long id,
                             @RequestBody Map<String, Object> body) {
        requireTenantHeader(headerTenantId);
        service.setMembers(id, userIdsOf(body));
        return R.ok();   // R.ok() 无参重载已存在（R.java:22），不要用 R.ok(null)
    }

    /** 本租户可选用户（已排除 viewer，spec P3）。路径含 candidate-users，必须早于 /{id} 匹配。 */
    @GetMapping("/candidate-users")
    public R<List<Map<String, Object>>> candidateUsers(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.candidateUsers());
    }

    /** JSON 数组里的数字会被 Jackson 给成 Integer，必须逐个转 Long，否则 List&lt;Long&gt; 强转会炸。 */
    private static List<Long> userIdsOf(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("userIds");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(v -> v instanceof Number n ? n.longValue()
                : Long.parseLong(String.valueOf(v).trim())).toList();
    }

    private static void requireTenantHeader(Long headerTenantId) {
        if (headerTenantId == null) {
            throw new IllegalArgumentException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
    }
}
```

> 已核实 `R` 类（`company-rag-common/.../model/R.java`）有 `ok(T)` 与**无参** `ok()` 两个工厂 ⇒ 无数据成功返回一律写 `R.ok()`，与 `CacheManageController:26` 的 `R<Void>` 写法一致。`userIdsOf` 用的是 `instanceof List<?>` 模式匹配 + `Number#longValue`，**不存在 unchecked 转换**，故不要保留 `@SuppressWarnings("unchecked")`（多余的抑制会掩盖日后真加进来的 unchecked 操作）。

### 13.2 Controller 单测（对齐 `WorkflowDefinitionControllerTest` 的 Mockito standalone 风格）

新建 `company-rag-web/src/test/java/com/company/rag/web/controller/ApproverGroupControllerTest.java`，4 例：

```java
    @Test void missingTenantHeader_rejectedBeforeTouchingService()   // assertThrows(IllegalArgumentException) + verifyNoInteractions(service)
    @Test void list_passesThroughAndWrapsInR()                        // service 返回 2 条 → R.data 大小 2
    @Test void setMembers_normalizesIntegerUserIdsToLong()            // body 传 [10,11]（Integer）→ 捕获参数是 List<Long>
    @Test void delete_returnsOutcomeFromService()                     // 断言透传不吞清单
```

实现体按上述语义逐条写全（每例 5–10 行，`mock(ApproverGroupService.class)` + `new ApproverGroupController(service)`）。

### 13.3 `.gientech/harness/api-contracts.md` 登记

在「审批中心」小节（`### GET /api/approvals` 之前）插入新小节，并把 `GET /api/approvals` 的参数行改为：

```
- **参数**：`role`（可选，按审批角色过滤）、`groupId`（可选，收敛到指定分组）
- **可见性**：`approver_group_id` 非空的分组任务只对**组内成员**可见（SQL 内 EXISTS 过滤，走当前租户 schema + RLS）；`approver_role` 为空又非分组的行不存在（`chk_wf_appr_target` 强制二者恰居其一）
- **注意**：显式传 `role` 时分组任务（`approver_role IS NULL`）会被该条件排除 —— 按角色筛选与按分组筛选语义互斥，不是漏单
- **异常**：无当前用户 id（无认证上下文）⇒ 403，不返回空列表
```

新小节内容（逐条对齐 spec §5 的 7 个端点，含鉴权、B 类 409 与「清空成员被拒」两条硬规则）：

```markdown
## 审批分组管理

租户内审批分组（`approver_group` / `approver_group_member`，均在租户 schema 内，RLS 生效）。类级鉴权 `hasRole('ADMIN')` —— 分组是管理动作，与用户管理同档。所有端点 `X-Tenant-Id` 必填，缺失返回 400。

### GET /api/approver-groups
- **说明**：本租户分组列表（含 `memberCount`）
- **响应**：`R<List<ApproverGroup>>`

### POST /api/approver-groups
- **说明**：建组。**无角色字段** —— 分组不携带任何角色语义（分组归属即审批资格）
- **请求体**：`{ "name": "财务组" }`
- **响应**：`R<ApproverGroup>`
- **异常**：`name` 空 ⇒ 400；本租户同名 ⇒ 409

### PUT /api/approver-groups/{id}
- **说明**：改名（被引用中允许改名，id 不变即不断链）
- **请求体**：`{ "name": "财务一组" }`
- **异常**：分组不存在 ⇒ 404；与本租户其它组同名 ⇒ 409

### DELETE /api/approver-groups/{id}
- **说明**：删组，同事务级联删成员
- **响应**：`R<{ deleted, referencingDefinitions, blockingPendingTasks }>`
- **两类引用，处置不同**：
  - **A 类（定义引用）**：`referencingDefinitions` 返回 `graphId=.../name=...` 清单，前端二次确认后**允许删**（可恢复：建新组、改定义指向新 id）。`spec_json` 解析失败的脏定义**保守计入**并标注「解析异常」
  - **B 类（存量 PENDING 任务引用）**：**硬拦 409**，文案列出 `taskId/instanceId` 清单。原因：级联删成员后这些任务成员判定恒 false、原审批人全 403，新建同名组是新 id 救不了旧任务，且系统当前**无改派/强制审批入口** ⇒ 永久死单

### GET /api/approver-groups/{id}/referencing-definitions
- **说明**：A 类引用预查（供删除二次确认前展示）
- **响应**：`R<List<String>>`

### GET /api/approver-groups/{id}/members
- **说明**：成员列表。返回 MyBatis `Map` 行，**键名即 SQL 列标签原样**（`MapWrapper.findProperty` 不做下划线转驼峰）：`user_id` / `username` / `display_name` / `role`
- **异常**：分组不存在 ⇒ 404（RLS 下他租户分组同样查不到，统一 404 不泄露存在性）

### PUT /api/approver-groups/{id}/members
- **说明**：全量覆盖式设置成员
- **请求体**：`{ "userIds": [10, 11] }`
- **异常**：`userIds` 为空/缺失 ⇒ **409**（清空成员会让该分组在途审批单永久无人可批）；含他租户用户 ⇒ 403（`user_id` 跨 schema 外键挡不住，服务层校验 `sys_user_tenant_rel`）；含 viewer ⇒ 400（审批接口类级门禁拒绝 viewer，入组无效）

### GET /api/approver-groups/candidate-users
- **说明**：本租户可选用户，**已排除 viewer**
- **响应**：`R<List<{ userId, username, displayName, role }>>`
```

### 13.4 验证

```bash
mvn -o -pl company-rag-web -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='ApproverGroupControllerTest,ApproverGroupServiceTest' -Dsurefire.failIfNoSpecifiedTests=false
bash scripts/check-module-deps.sh
```

---

## Task 14：前端解绑 `canApproveDoc`（G2 的硬前置，先红后绿）

> **顺序要求（spec §6.1）**：本 Task 必须与门禁同批或先于分组任务上线。否则 Service 层测试全绿、但业务 `user` 进审批中心看不到任何 workflow 审批 Tab —— 典型的「测试绿但功能不可用」。

### 14.1 新建回归锁 `ApprovalCenterUiGuardTest`（红灯）

`company-rag-web/src/test/java/com/company/rag/web/ApprovalCenterUiGuardTest.java`：

```java
package com.company.rag.web;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审批中心可见性回归锁（spec §6.1）。
 *
 * <p>存在理由：分组门禁与待办过滤全部通过后，业务 user 仍可能「看不到、点不到」——
 * 历史上 doc/flow 两个 Tab 由 {@code canApproveDoc = isAdmin || role === 'manager'} 守卫，
 * 而系统 role 取值域只有 admin/user/viewer，该判断实际恒等于 isAdmin。
 * Service 层测的是「直接调 API 能批」，测不出「用户看得到」，故必须用静态断言锁死。</p>
 *
 * <p>口径与 {@code WorkflowDdlTest} / {@code VendorAssetsTest} 一致：从 classpath 读资源做字符串守卫，
 * 不拉 Spring 上下文。</p>
 */
class ApprovalCenterUiGuardTest {

    private static String template() throws Exception {
        try (InputStream in = new ClassPathResource("templates/approval-center.html").getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void approvalTabs_areNotGuardedByCanApproveDoc() throws Exception {
        String html = template();
        for (String paneName : List.of("doc", "flow")) {
            String marker = "<el-tab-pane name=\"" + paneName + "\"";
            int at = html.indexOf(marker);
            assertThat(at).as("找不到 %s Tab 的 el-tab-pane，页面结构变了需同步本守卫", paneName).isGreaterThan(-1);
            String line = html.substring(at, html.indexOf('\n', at));
            assertThat(line).as("%s Tab 的 v-if 不得再引用 canApproveDoc", paneName)
                    .doesNotContain("canApproveDoc");
        }
    }

    @Test
    void managerRoleLiteral_isGone() throws Exception {
        // 全系统没有任何用户 role 为 manager（角色取值域见 sql/init.sql），
        // 该判断永不成立，留着就会让普通业务 user 永远看不到审批 Tab
        assertThat(template()).doesNotContain("role === 'manager'");
    }

    @Test
    void nonViewerVisibilityIsTheReplacement() throws Exception {
        // 替换判据必须存在：viewer 本就进不了审批接口，保留其不可见可少一次必然 403 的请求
        assertThat(template()).contains("canEnterApproval");
    }
}
```

```bash
mvn -o -pl company-rag-web -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='ApprovalCenterUiGuardTest' -Dsurefire.failIfNoSpecifiedTests=false
```
预期：三例全红（现有 `:126`/`:204` 带 `canApproveDoc`，`:366` 有 `role === 'manager'`，无 `canEnterApproval`）。

### 14.2 `approval-center.html` 改动（`canApproveDoc` 全文共 6 处命中，逐一处置）

| 行 | 现状 | 处置 |
|---|---|---|
| `:30` | `<button class="hdr-btn" @click="goDocuments" v-if="canApproveDoc">📚 文档管理</button>` | `v-if` → `canEnterApproval` |
| `:126` | `<el-tab-pane name="doc" v-if="canApproveDoc">` | `v-if` → `canEnterApproval` |
| `:204` | `<el-tab-pane name="flow" v-if="canApproveDoc">` | `v-if` → `canEnterApproval` |
| `:366` | `const canApproveDoc = isAdmin \|\| role === 'manager';` | 整行连同 `:363-365` 的四行注释一起替换为 `canEnterApproval`（见下） |
| `:835` | `if (canApproveDoc) loadDocPending();` | → `if (canEnterApproval) loadDocPending();` |
| `:842` | `activeTab, canApproveDoc, isAdmin, tool, toolGraph, doc, flow,` | 改为 `activeTab, canEnterApproval, isAdmin, tool, toolGraph, doc, flow,`（**漏这处会让模板全部拿到 undefined，两个 Tab 直接消失**） |

`:363-366` 四行替换为：

```js
        // 审批 Tab 的可见性与角色彻底解绑：分组归属只有后端 join 知道，前端再算一份就是第三个
        // 角色/归属来源（正是 spec §1.4 否决双轨的同款病灶）。前端拿到什么就展示什么，空列表即「无待办」。
        // 只保留 viewer 不可见：viewer 本就进不了审批接口（类级 hasAnyRole('ADMIN','USER')），省一次必然 403。
        const canEnterApproval = role !== 'viewer';
```

**`:362` 的 `const isAdmin = role === 'admin';` 必须保留** —— 它另有两处独立使用（`:163` 历史记录卡片 `v-if="isAdmin"`、`:821` `if (isAdmin && !historyLoaded)`），与本 Task 无关，删掉会连带打断历史功能。

`:35-36` 的 Tab 归并注释里「文档发布审批…（需 approverRole/ADMIN）…权限差异由 v-if 保留」这两句在本 Task 后即为错话（可见性已不再由角色 v-if 表达），改为：

```html
             文档发布审批是「流程实例上的发布待办」（可见性由后端按 approverRole / 分组归属过滤，前端不预判）。
             语义与权限都不同，故只做入口归并，用 Tab 隔离，前端拿到什么展示什么。 -->
```

改造完成后校验（必须零命中）：

```bash
grep -n "canApproveDoc\|role === 'manager'" company-rag-web/src/main/resources/templates/approval-center.html
```

approve/reject 按钮：现状即未按角色隐藏（已核实无 `v-if` 角色判断），**零改动**；403/409 走既有错误提示。

```bash
mvn -o -pl company-rag-web -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='ApprovalCenterUiGuardTest,VendorAssetsTest' -Dsurefire.failIfNoSpecifiedTests=false
```

---

## Task 15：前端管理页分组卡片 + 审批中心分组筛选

### 15.1 `index.html`：`👤 用户` 改 `🛠 管理`

1. `:129` 按钮文案 `👤 用户` → `🛠 管理`（`v-if="role === 'admin'"` 与 `currentTab = 'user'` 保持不变，避免连带改 tab key）。
2. `currentTab === 'user'` 容器（`:250` 起）末尾、其闭合 `</div>` 之前，追加「审批分组」卡片：

```html
            <!-- ===== 审批分组（spec §6.2）=====
                 建组对话框只有一个 name 输入框：分组不携带任何角色语义，
                 加了角色字段就会重新引入 §1.4 已否决的「角色 + 分组」双轨漂移。 -->
            <el-card style="margin-top: 20px;">
                <template #header>
                    <div style="display: flex; justify-content: space-between; align-items: center;">
                        <span style="font-weight: 600;">审批分组</span>
                        <div>
                            <el-button size="small" @click="loadGroups">刷新</el-button>
                            <el-button size="small" type="primary" @click="openGroupCreate">新建分组</el-button>
                        </div>
                    </div>
                </template>
                <el-table :data="groups.list" size="small" empty-text="暂无审批分组">
                    <el-table-column prop="name" label="分组名称" />
                    <el-table-column label="成员数" width="100">
                        <template #default="{ row }">{{ row.memberCount == null ? '—' : row.memberCount }}</template>
                    </el-table-column>
                    <el-table-column label="操作" width="240">
                        <template #default="{ row }">
                            <el-button size="small" @click="openGroupRename(row)">改名</el-button>
                            <el-button size="small" @click="openGroupMembers(row)">成员</el-button>
                            <el-button size="small" type="danger" @click="removeGroup(row)">删除</el-button>
                        </template>
                    </el-table-column>
                </el-table>
            </el-card>

            <el-dialog v-model="groups.createVisible" title="新建审批分组" width="420px">
                <el-form label-width="80px">
                    <el-form-item label="名称"><el-input v-model="groups.draftName" placeholder="如：财务组" maxlength="64" /></el-form-item>
                </el-form>
                <template #footer>
                    <el-button @click="groups.createVisible = false">取消</el-button>
                    <el-button type="primary" @click="submitGroupCreate" :loading="groups.saving">创建</el-button>
                </template>
            </el-dialog>

            <el-dialog v-model="groups.membersVisible" :title="'成员管理：' + (groups.current && groups.current.name || '')" width="640px">
                <!-- 候选人来自 candidate-users，已排除 viewer（P3：viewer 进不了审批接口） -->
                <el-transfer v-model="groups.memberIds" :data="groups.candidates"
                             :titles="['可选', '组内成员']"
                             :props="{ key: 'userId', label: 'label' }" />
                <div class="muted" style="margin-top: 8px;">清空成员会被后端拒绝（至少保留 1 人），否则该分组在途审批单将永久无人可批。</div>
                <template #footer>
                    <el-button @click="groups.membersVisible = false">取消</el-button>
                    <el-button type="primary" @click="submitGroupMembers" :loading="groups.saving">保存</el-button>
                </template>
            </el-dialog>
```

3. `setup()` 内新增状态与函数。

> **必须用该页已有的 `apiRequest(url, options)`（`:728`），不要用 `AuthClient.apiFetch`**：`index.html` 内**没有** `authHeaders()` 函数（那是 `approval-center.html:390` 才有的），`index.html` 的惯例是 `apiRequest` 内部自动注入 `'X-Tenant-Id': currentTenantId.value` 与 Bearer 头、并**直接返回已解析的 json**（401 已由 `AuthClient` 兜底跳转，返回 `null`）。所以判成功的写法是 `json && json.code === 200`，取数据是 `json.data`，**没有 `res.ok` / `res.status` 可用**。
>
> **插入锚点（已核实）**：用户 tab 容器是 `<div v-if="currentTab === 'user'" class="tenant-management">`（`:250`），其闭合 `</div>` 在 `:413`。分组卡片与两个 dialog 插到 `:413` 之前。
> **`el-transfer` 可用性**：该页 `:10` 引入 `element-plus.full.min.js`（full 构建含 transfer），且全站已 `app.use(ElementPlus)`，无需额外注册。

```js
        const groups = reactive({
            list: [], candidates: [], memberIds: [],
            current: null, draftName: '', saving: false,
            createVisible: false, membersVisible: false,
        });

        async function loadGroups() {
            const json = await apiRequest('/api/approver-groups');
            if (json && json.code === 200) {
                groups.list = json.data || [];
            } else {
                ElementPlus.ElMessage.error('分组加载失败：' + ((json && json.msg) || json));
            }
        }

        function openGroupCreate() { groups.draftName = ''; groups.createVisible = true; }

        async function submitGroupCreate() {
            groups.saving = true;
            try {
                const json = await apiRequest('/api/approver-groups', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ name: groups.draftName }),
                });
                if (json && json.code === 200) {
                    groups.createVisible = false;
                    await loadGroups();
                } else {
                    ElementPlus.ElMessage.error('建组失败：' + ((json && json.msg) || json));
                }
            } finally { groups.saving = false; }
        }

        async function openGroupRename(row) {
            const name = window.prompt('分组新名称', row.name);
            if (name == null || !name.trim() || name.trim() === row.name) return;
            const json = await apiRequest('/api/approver-groups/' + row.id, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name.trim() }),
            });
            if (json && json.code === 200) await loadGroups();
            else ElementPlus.ElMessage.error('改名失败：' + ((json && json.msg) || json));
        }

        async function openGroupMembers(row) {
            groups.current = row;
            groups.saving = true;
            groups.membersVisible = true;
            try {
                const [cand, members] = await Promise.all([
                    apiRequest('/api/approver-groups/candidate-users'),
                    apiRequest('/api/approver-groups/' + row.id + '/members'),
                ]);
                if (!(cand && cand.code === 200)) {
                    ElementPlus.ElMessage.error('候选人加载失败：' + ((cand && cand.msg) || cand));
                    return;
                }
                // viewer 不会出现在候选人里（后端已排除，spec P3）
                groups.candidates = (cand.data || []).map(u => ({
                    userId: u.userId,
                    label: (u.displayName || u.username) + '（' + u.username + ' / ' + u.role + '）',
                }));
                if (members && members.code === 200) {
                    // MyBatis 返回 Map 时键名就是 SQL 列标签原样（MapWrapper.findProperty 直接返回入参，
                    // 不套 map-underscore-to-camel-case），故这里是 user_id 而非 userId
                    groups.memberIds = (members.data || []).map(m => m.user_id);
                } else {
                    ElementPlus.ElMessage.error('成员加载失败：' + ((members && members.msg) || members));
                }
            } finally { groups.saving = false; }
        }

        async function submitGroupMembers() {
            groups.saving = true;
            try {
                const json = await apiRequest('/api/approver-groups/' + groups.current.id + '/members', {
                    method: 'PUT',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ userIds: groups.memberIds }),
                });
                if (json && json.code === 200) {
                    groups.membersVisible = false;
                    await loadGroups();
                } else {
                    // 409（清空成员）、403（他租户用户）等硬拦文案直接展示，前端不另算一份判据
                    ElementPlus.ElMessage.error('成员保存失败：' + ((json && json.msg) || json));
                }
            } finally { groups.saving = false; }
        }

        async function removeGroup(row) {
            // 删除二次确认分两类：A 类定义引用（可继续删）、B 类 PENDING 任务引用（后端直接 409）
            let refs = [];
            const pre = await apiRequest('/api/approver-groups/' + row.id + '/referencing-definitions');
            if (pre && pre.code === 200) refs = pre.data || [];   // 预查失败不阻断：真正判定在后端 delete 里
            const tip = refs.length
                ? `以下 ${refs.length} 个工作流定义引用了该分组，删除后这些流程的审批节点将无人可批（需改指向新组）：\n`
                    + refs.join('\n') + '\n\n仍要删除？'
                : `确认删除分组「${row.name}」？成员关系会一并删除。`;
            if (!window.confirm(tip)) return;
            const json = await apiRequest('/api/approver-groups/' + row.id, { method: 'DELETE' });
            if (json && json.code === 200) await loadGroups();
            else ElementPlus.ElMessage.error('删除失败：' + ((json && json.msg) || json));
        }
```

4. `onMounted`（`:2015`）内的 admin 分支改为同处追加一行 —— **该页 `role` 是 `ref`（`:662`），脚本里必须写 `role.value`**（模板里才自动解包）：
   ```js
            if (role.value === 'admin') {
                loadUsers();
                loadGroups();
            }
   ```
5. `setup()` 的 `return { ... }` 中补 `groups, loadGroups, openGroupCreate, submitGroupCreate, openGroupRename, openGroupMembers, submitGroupMembers, removeGroup`。

### 15.2 `approval-center.html`：分组下拉筛选

**锚点澄清**：doc 与 flow 是**两个独立 `el-tab-pane`、各自一张卡片**，不存在「两个 Tab 的公共卡片」；而 `loadDocPending` 是同一个函数一次请求同时喂两个列表（`:594`）。故筛选控件放在 `<el-tabs v-model="activeTab">`（`:38`）**之前**、`</div class="container">` 之内，一个控件对两个 Tab 都可见，避免复制两份 HTML 造成状态漂移：

```html
            <!-- 分组筛选：不选即维持现状（不传 groupId）。成员可见性由后端过滤，前端不预判归属。
                 刻意放在 el-tabs 之外：这一个筛选同时作用于「发布审批」与「流程审批」两个列表
                 （二者共用 loadDocPending 的一次请求），放某个 pane 内会让另一个 Tab 看不到筛选态。 -->
            <div style="margin-bottom: 10px;">
                <el-select v-model="groupFilter" size="small" clearable placeholder="全部审批分组"
                           style="width: 200px;" @change="loadDocPending">
                    <el-option v-for="g in groupOptions" :key="g.id" :label="g.name" :value="g.id" />
                </el-select>
            </div>
```

脚本侧：

```js
        const groupFilter = ref(null);
        const groupOptions = ref([]);

        async function loadGroupOptions() {
            // 分组列表是可选增强：非 admin 拿 403 时静默降级为「不筛选」，不打错误提示
            try {
                const res = await AuthClient.apiFetch('/api/approver-groups', { headers: authHeaders() });
                if (res.ok && res.status === 200) {
                    const json = await res.json();
                    if (json.code === 200) groupOptions.value = json.data || [];
                }
            } catch (e) { /* 忽略：筛选是增强项，失败不影响待办主链路 */ }
        }
```

`loadDocPending` 内的请求 URL 改为按筛选拼接（保持「一次请求同时喂 doc 与 flow 两个 Tab」的现状，不翻倍打库）：

```js
                const url = groupFilter.value == null
                    ? '/api/approvals'
                    : '/api/approvals?groupId=' + encodeURIComponent(groupFilter.value);
                const res = await AuthClient.apiFetch(url, { headers: authHeaders() });
```

`onMounted` 内 `if (canEnterApproval) { loadDocPending(); loadGroupOptions(); }` —— **就是 Task 14.2 表格里 `:835` 那一行的同一处**（14 已把它改成 `if (canEnterApproval) loadDocPending();`，本 Task 在此基础上追加 `loadGroupOptions();`），不是新增第二处调用。

最后：`setup()` 的 `return { ... }`（`:841` 起）里补 `groupFilter, groupOptions, loadGroupOptions`。**漏这处模板拿不到这三个符号，`el-select` 会静默渲染成空白控件**（Vue 只对未声明的插值报 warn，不会让测试变红，本 Task 无前端单测兜底）。

### 15.3 验证（不新增前端单测，spec 未要求）

```bash
mvn -o -pl company-rag-web -am -Dmaven.repo.local="$MAVEN_REPO_LOCAL" test \
  -Dtest='ApprovalCenterUiGuardTest,ApproverGroupServiceTest,ApproverGroupControllerTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
```
再人工核验 `index.html` / `approval-center.html` 的 Vue 插值闭合（页面是 Thymeleaf 模板，`{{ }}` 与 `th:` 混用易错）。

---

## Task 16：真机验收（DDL 与权限级变更，必须实跑）

> 数据库变更属高风险项，单测只能证明 DDL 文本正确，证不了 RLS/约束在真库成立。

1. 重打 boot jar 并确认新符号在包内：
   ```bash
   WALKTHROUGH_PACKAGE_ONLY=1 scripts/walkthrough-run-app.sh
   bash scripts/check-boot-jar-fresh.sh
   cd /d/tmp && rm -rf jarcheck-group && mkdir jarcheck-group && cd jarcheck-group \
     && unzip -o -q /d/tmp/CompanyRag/company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar 'BOOT-INF/lib/company-rag-common-*.jar' \
     && unzip -o -q BOOT-INF/lib/company-rag-common-*.jar 'com/company/rag/common/constant/ApproverGroupDdl.class' \
     && javap -p com/company/rag/common/constant/ApproverGroupDdl.class | grep -c 'build'
   ```
   预期 ≥ 1。
2. 起本地实例：`powershell -File D:/tmp/start-app-walkthrough.ps1`（含 8080 占用预检）。启动日志必须出现 `approver_group 表迁移完成：处理 N 个 schema`（Task 4 runner 生效证据）与 workflow 迁移日志。
3. 结构取证（`docker exec -i docker-pgvector-1 psql -U postgres -d company_rag`）：
   - `\dt tenant_*.approver_group*` 两表存在；
   - `SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint WHERE conname='chk_wf_appr_target';` ⇒ **每个 schema 恰好一条**（多于一条即 §3.2 的「两条 CHECK」漂移真实发生，必须回查约束名一致性）；
   - `SELECT count(*) FROM pg_indexes WHERE schemaname='tenant_1' AND indexname LIKE 'idx_tenant_1_approver_group%';` ⇒ 4；
   - `SELECT polname FROM pg_policy WHERE polrelid='tenant_1.approver_group'::regclass;` ⇒ `tenant_isolation_approver_group`。
4. 行为取证（`X-Tenant-Id` 用本地已有租户）：
   - V-G1 建组 → 加成员（用本租户两个 user id）→ 成员列表可见；
   - V-G2 用 SQL 直接插一条 `approver_group_id=<组id>`、`approver_role=NULL`、`status='PENDING'` 的审批单 → 组内 **user** 账号 `GET /api/approvals` 能看到、`POST /approve` 成功；组外 user 看不到该单且直接 approve 返回 `code=403`；
   - V-G3 第二成员再批同一单 ⇒ `code=409`（G3，零改动验证）；
   - V-G4 `DELETE` 该组 ⇒ `code=409` 且文案含被卡住的 taskId（B 类硬拦）；先批完再删 ⇒ 成功；
   - V-G5 `PUT /members` 传 `{"userIds":[]}` ⇒ `code=409`；传他租户 user id ⇒ `code=403`；传 viewer id ⇒ `code=400`；
   - V-G6 约束验证：`INSERT INTO tenant_X.workflow_approval_task (...) VALUES (..., NULL role, NULL group, ...)` ⇒ `23514` 违反 `chk_wf_appr_target`（P2 fail-open 防线成立）；
   - V-G7 保存一个 `approverGroup` 指向不存在 id 的工作流定义 ⇒ `code=400` 且文案含 `id=`；
   - V-G8 平台 **admin** 账号（非该组成员）对分组审批单 `POST /approve` ⇒ `code=403`（spec §4.2 分组分支无超管兜底，与角色分支的 ADMIN 放行语义刻意不同）；
   - V-G9 跨租户同 id 分组不命中（§4.1-4）：在租户 B 建一个与 V-G1 同 id 的分组（各租户 schema 内 BIGSERIAL 天然会撞 id），把租户 B 的某审批单指向它，用租户 A 的组内成员账号 approve ⇒ `code=403`（A 的成员关系不得命中 B 的同 id 分组）。
5. 清理：只删自己造的、带明确前缀/固定 id 的行（分组、成员、审批单、测试定义），复核残留 0。
6. 停实例：`taskkill //F //T //PID <pid>`，复查 8080 无监听。**不动** `company-rag-app` / `docker-pgvector-1`。

---

## Task 17：文档回写与提交

1. `deploy-log.md` 新增 `### Git Push #49`，格式沿用 #48（record_no / push_time / commit_type / task_id / task_name / branch / remote / staged_files / commit_message / push_command / push_exit_code / remote_head / result / note），并**必须单列 P5 的 DBA 手工执行项**：
   - 「生产以非属主 `company_rag_app` 启动时 V11/V12 因 `must be owner` 降级 warn，结构不落地，需 DBA 以 superuser 手工执行 `sql/migrations/V11__approver_group.sql` 与 `V12__approval_task_group.sql`（Flyway 已 exclude，与 V7 同口径）。新租户走 `createTenantSchema` 不受本条影响。」
   - 如实登记：哪些窄命令实跑、退出码、真机验收 V-G1…V-G7 的实际 `code`、未跑项（全仓 `mvn test`、`-Pintegration-test`、任何 `*IT.java`）。
2. 提交与推送：
   ```bash
   git add -A
   git commit -m "feat(workflow): 审批分组能力与分组归属门禁"
   git push gitee main
   git push origin main
   ```
   - 推送前 `git merge-base --is-ancestor <remote-tip> HEAD` 两侧都校验 fast-forward。
   - **禁止** `--force`、**禁止** `--no-verify`（两侧 pre-push 实跑 `scripts/verify.sh`）。
   - github 若 curl 28/56 失败，**不重试**，如实登记。
   - 推送后 `git ls-remote` 取实际远端 tip 回写 #49；本条记录所在提交按仓库既有循环惯例随下一次改动推送，并在 note 中声明。

---

## 交付须如实说明

- Task 1 / 6 / 9 / 11 / 14 的红灯原文（`cannot find symbol` 或失败断言消息），以及对应绿灯的 `Tests run` 数字
- `bash scripts/check-module-deps.sh` 与 `bash scripts/verify.sh` 的实际末行输出
- Task 16 是否真机验收、V-G3/V-G6 的实际返回码与 PG 错误码、V-G8/V-G9（admin 非成员 403、跨租户同 id 分组不命中）的实际返回码、`chk_wf_appr_target` 每 schema 是否恰好一条
- **未执行项**：全仓 `mvn test`、`-Pintegration-test`、任何 `*IT.java`（`JsonGraphWorkflowIT` / `WorkflowInfraIntegrationIT` 仅补构造第 5 参保持可编译，未实跑）
- **IT 隐患登记**：`WorkflowInfraIntegrationIT:108-112` 手写建表（非 `WorkflowDdl.build()`）缺 `approver_group_id` 列，`listPending` 新 SQL 显式引用该列 —— 若日后启用 `*IT.java`（`-Pintegration-test`）必须先给该处补列，否则 `listPending` 撞 `42703`；`JsonGraphWorkflowIT:236` 走 `WorkflowDdl.build()`，Task 2 之后自动带新列，不受影响
- **本次不修**（spec 已确认范围外）：`WorkflowGraphRegistry.approverRoleOf` 的 `manager` 缺省值（P8）、改派接口 `PUT /api/approvals/{id}/reassign`（P6 后续独立立项）、`listPending` 的分页与排序（超范围）
- 与 spec 的实现级订正见 §0.1，其中「门禁直接依赖 Mapper 而非 Service」已随 spec v1.1 回写 §4.1（避免 `workflow → web` 反向依赖），其余两处（占位符风格、不提供 `buildDrop`）仍按计划口径执行
