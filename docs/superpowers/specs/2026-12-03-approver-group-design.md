# 审批分组（approver_group）与分组归属门禁 — 设计文档 v1

日期：2026-12-03
状态：v1.1（设计待评审，未实施；2026-12-03 评审勘误：错误码拆分、runner 职责、门禁伪代码依赖落点、前端请求封装口径、空白值口径、EXISTS 措辞、测试断言归属、P5 授权主因）
范围：`sql/migrations/V11__approver_group.sql`（新建两张租户表）+ `V12__approval_task_group.sql`（`workflow_approval_task` 增列并放开 `approver_role` 非空）+ `company-rag-common` 新增 `ApproverGroupDdl`、`WorkflowDdl` 建表模板同步新列与 CHECK（§3.2）+ `company-rag-tenant` 的 `TenantServiceImpl.createTenantSchema()` 接入建表（§3.3）+ `company-rag-workflow` 新增分组实体/Mapper、`GraphSpecValidator` 规则 3 改写、`WorkflowDefinitionService` 分组存在性检查、门禁改造与建单侧透传 + `company-rag-web` 新增 `ApproverGroupController` + `index.html` 管理页分组卡片 + `approval-center.html` 解绑 `canApproveDoc` 与待办筛选 + `.gientech/harness/api-contracts.md` 契约登记
范围外：工作流画布（本 spec 是其前置，画布 spec 单独立项）、`sys_user` / `sys_tenant` / `sys_user_tenant_rel` 三张 public 表的任何改动、`sys_user.role` 的语义与取值域、`WorkflowGraphRegistry.approverRoleOf` 的 `manager` 缺省值、内置图（Java 注册）的审批人配置方式、`ToolApprovalConverger` 等 agent 侧工具审批链路

> **本 spec 是工作流画布 spec 的前置。** 画布的 interrupt 节点需要一个「业务人员看得懂的审批人选择器」，其数据源与判定语义由本 spec 提供。本 spec 不依赖画布，可独立上线。

---

## 一、问题与证据

### 1.1 现状：审批人只能配成三种权限角色之一

| # | 事实 | 证据 |
|---|------|------|
| 1 | 审批任务只有一个角色列 | `WorkflowDdl.java:103` `approver_role VARCHAR(64) NOT NULL` |
| 2 | 门禁是该列与当前用户角色做字符串 equals，`ADMIN` 无条件放行 | `WorkflowApprovalService.assertCanApprove`（约 `:262`） |
| 3 | 系统全部角色只有三个值，且不是表、是 `public.sys_user.role` 一列 | `SecurityUser.java`（`ROLE_ADMIN`/`ROLE_USER`/`ROLE_VIEWER`）、`UserServiceImpl.isValidRole` |
| 4 | 全局只允许存在一个 `admin` 账号 | `UserServiceImpl.java:52`（创建）、`:207-213`（改角色） |
| 5 | 待办列表按当前用户 role 过滤，`GET /api/approvals` 已支持可选 `role` 参数 | `WorkflowApprovalController.listPending` |

### 1.2 由此产生的实际缺陷

业务上「财务组审批」「部门经理审批」这类审批人配置**无法表达**。能写进 `approver_role` 的只有 `admin`/`user`/`viewer` 三个权限角色，于是：

- 写 `user` → 全系统所有 `user` 都能在待办里看到这单并批掉，审批范围失控；
- 写 `admin` → 因证据 4，**实际只有那唯一的平台管理员账号能批**，成为单点；
- 写 `viewer` → **永远批不了**：`WorkflowApprovalController.java:23` 类级 `@PreAuthorize("hasAnyRole('ADMIN','USER')")` 让 viewer 连审批接口都进不去。

### 1.3 现成的反例：`manager` 缺省值是同一缺陷的存量实例

| # | 事实 | 证据 |
|---|------|------|
| 1 | 图未声明审批角色时缺省返回 `manager` | `WorkflowGraphRegistry.java:81`（def 不存在时直接返回）、`:83`（`getOrDefault(nodeId, "manager")`） |
| 2 | 全系统没有任何用户 role 为 `manager`（全仓检索无此角色定义） | 证据 1.1-3 的取值域 |
| 3 | 故缺省路径产生的审批单只有平台 admin 能批 | 由 1.1-2 + 1.1-4 推出 |
| 4 | 前端同类判断永不成立 | `approval-center.html:366` `role === 'manager'` |

本 spec **不修** 1.3-1/2/3（改 `approverRoleOf` 缺省值会影响在跑的内置图实例），但 `:366` 的前端判断**必须随本 spec 一并移除**（§6.1）——在分组方案下它不再是无害的僵尸代码，而是直接废掉 G2 的拦截器。后端 `manager` 缺省登记为已知不一致。

### 1.4 「角色 + 分组」双轨方案被否决的实证

评审中曾提出：分组表带 `role_type`（取 `admin`/`user`/`viewer`），门禁仍看角色，分组只决定待办可见性。**该方案存在无法闭合的一致性缺陷，予以否决**：

设分组 `role_type=admin`、成员 zhangsan 实际 role=`user`：

| 步骤 | 结果 |
|------|------|
| 建单 | `approver_role='admin'` |
| zhangsan 看待办 | `listPending` 按 role 过滤，他是 `user` → **看不到这单** |
| zhangsan 直接调 approve | `assertCanApprove` `need=admin` vs `current=user` → **403** |
| 谁能批 | 仅那唯一的平台 admin 账号 |

漂移有三个来源，其中最后一个**结构上无法拦截**：

| 来源 | 位置 | 能否写时校验 |
|------|------|--------------|
| 加成员时角色已不匹配 | 分组管理 | 能 |
| 后改分组 `role_type` | 分组编辑 | 能 |
| 后改用户 role | `UserServiceImpl.java:207` 允许改 role | **不能** |

第三条要在改 role 时反查「该用户是否在某分组内」，`company-rag-tenant` 就必须能读 `approver_group_member`，而该表的属主模块是 `workflow`/`web` —— **`tenant → workflow`/`tenant → web` 违反铁律 R1 依赖方向**，`scripts/check-module-deps.sh` 会失败。故一致性唯一可靠的位置是**读时**；一旦接受读时校验，`role_type` 这列就再无收益（它唯一的作用是给门禁提供角色值，而该值本可不需要）。

**结论：分组不携带任何角色语义。** 门禁改为按分组归属判定，`role_type` 从设计上不存在，不一致在结构上不可能发生。

---

## 二、设计目标与不变量

| # | 目标 | 验收判据 |
|---|------|----------|
| G1 | 业务人员用「财务组」这类业务名配置审批人，不接触 `admin`/`user`/`viewer` | interrupt 节点只需选一个分组 |
| G2 | 组内**任何人**都能审批该单 | 组内 admin 与 user 均可 approve 成功，**且在审批中心可见可点**（前端解绑 `canApproveDoc`，§6.1；仅 API 可批不算达成） |
| G3 | 任一人审批后其他人无法再审批 | 第二人调用返回 409（**现状已满足，零改动**：`atomicFlipDecision` 是 `PENDING→APPROVED/REJECTED` 条件更新，0 行即 `approve:105` 抛 `ConflictException`） |
| G4 | 分组任务只对组内成员可见 | 非成员待办列表不出现该单 |
| G5 | 存量任务与内置图行为**逐字不变** | `approver_group_id IS NULL` 的任务走原 role 分支 |
| G6 | 新增分支一律 fail-closed | 分组查不到 / 成员关系不成立 → 403，绝不回落到角色分支 |

---

## 三、数据层

### 3.1 V11：两张租户表

沿用 V7 的模式：对 `information_schema.schemata WHERE schema_name LIKE 'tenant_%'` 循环，DDL 单一来源在 `company-rag-common`，迁移文件与常量类逐字一致（由守卫测试锁死，见 §7）。

```sql
-- %1$I = schema 名
CREATE TABLE IF NOT EXISTS %1$I.approver_group (
    id          BIGSERIAL PRIMARY KEY,
    tenant_id   BIGINT       NOT NULL,
    name        VARCHAR(64)  NOT NULL,
    created_at  TIMESTAMP    DEFAULT now(),
    updated_at  TIMESTAMP    DEFAULT now()
);
CREATE TABLE IF NOT EXISTS %1$I.approver_group_member (
    id          BIGSERIAL PRIMARY KEY,
    tenant_id   BIGINT       NOT NULL,
    group_id    BIGINT       NOT NULL,
    user_id     BIGINT       NOT NULL,
    created_at  TIMESTAMP    DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_name    ON %1$I.approver_group (name);
CREATE INDEX        IF NOT EXISTS idx_%1$s_approver_group_mem_gid ON %1$I.approver_group_member (group_id);
CREATE INDEX        IF NOT EXISTS idx_%1$s_approver_group_mem_uid ON %1$I.approver_group_member (user_id);
-- 防同一用户重复入组（服务层亦校验，双保险）
CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_approver_group_mem_uniq ON %1$I.approver_group_member (group_id, user_id);
```

`name` 的唯一索引**建在租户 schema 内**，故天然只在本租户唯一 —— 两个租户都能有「财务组」，这是选择租户 schema 而非 `public` 的直接收益之一。

隔离与授权逐字对齐 V7 的 6 行 `EXECUTE format(...)` 模板，对两张表各来一遍：

```sql
-- 对 approver_group / approver_group_member 各执行一遍，<t>=表名，<p>=该表的策略名后缀
ALTER TABLE %1$I.<t> ENABLE ROW LEVEL SECURITY;
ALTER TABLE %1$I.<t> FORCE ROW LEVEL SECURITY;
DROP  POLICY IF EXISTS tenant_isolation_<p> ON %1$I.<t>;
CREATE POLICY tenant_isolation_<p> ON %1$I.<t> FOR ALL TO company_rag_app
    USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.<t> TO company_rag_app;
GRANT USAGE, SELECT ON SEQUENCE %1$I.<t>_id_seq TO company_rag_app;
```

策略名取 `tenant_isolation_approver_group` 与 `tenant_isolation_approver_group_member`，与 V7 的 `tenant_isolation_wf_definition` / `tenant_isolation_wf_instance` 命名法一致（Postgres 策略名本就只有表内唯一，但沿用仓库惯例便于排查）。

**为什么不放 `public`**（评审曾倾向 public，此处记录否决理由）：

| 维度 | public | 租户 schema（采纳） |
|------|--------|---------------------|
| 隔离手段 | 现有 3 张 public 表按约定 `DISABLE ROW LEVEL SECURITY`（`V1:44-49`），新表若跟随则**每条 SQL 必须手写 `tenant_id=?`**，漏一处即泄露他租户分组名与成员名单 | RLS + policy 现成，SQL 不写 tenant_id 也无法越权（对齐 `WorkflowDefinitionMapper` 注释的口径） |
| 分组重名 | 全局唯一索引撞车，逼业务人员起 `t12_财务组` | 租户内唯一，可重名 |
| 定位一致性 | public 现有表全是平台表（用户/租户/关联），塞入租户业务表自相矛盾 | 与 `workflow_definition` 同类同法 |

管理页面是平台级入口，但**页面平台级 ≠ 数据平台级**：页面带 `X-Tenant-Id` 操作本租户分组，与 documents 页同法。

### 3.2 V12：审批任务表增列（并同步进建表模板）

**列定义与约束名必须抽成 `WorkflowDdl` 内的共享常量，被「新建租户 CREATE」与「存量租户 ALTER」两条路径共用**（禁止在 V12 里另写一份字面量，理由见本节末）。

```java
// WorkflowDdl 内新增，供建表模板与 V12 共同引用
public static final String APPROVER_GROUP_ID_COLUMN = "approver_group_id BIGINT NULL";
public static final String APPROVER_TARGET_CONSTRAINT = "chk_wf_appr_target";
public static final String APPROVER_TARGET_CHECK =
    "((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1)";
```

**路径 A —— 新建租户（`WorkflowDdl.TEMPLATE` 的 `workflow_approval_task` 段，现状 `:98-110`）**：`approver_role VARCHAR(64) NOT NULL` 改为可空、增 `approver_group_id` 列、表尾加 `CONSTRAINT APPROVER_TARGET_CONSTRAINT CHECK (APPROVER_TARGET_CHECK)`。新库天然满足约束，无需 ALTER。

**路径 B —— 存量租户（V12）**：

```sql
ALTER TABLE %1$I.workflow_approval_task ADD COLUMN IF NOT EXISTS approver_group_id BIGINT NULL;
ALTER TABLE %1$I.workflow_approval_task ALTER COLUMN approver_role DROP NOT NULL;
ALTER TABLE %1$I.workflow_approval_task DROP CONSTRAINT IF EXISTS chk_wf_appr_target;
ALTER TABLE %1$I.workflow_approval_task
    ADD CONSTRAINT chk_wf_appr_target
    CHECK ((approver_role IS NOT NULL)::int + (approver_group_id IS NOT NULL)::int = 1);
```

**两条路径共用常量的硬收益 —— 否则会产生两条 CHECK**：`DROP CONSTRAINT IF EXISTS` 只认得与 `ADD CONSTRAINT` 同名的约束。若新租户走 CREATE 时约束名写成别的（如模板里手写 `chk_wf_appr_target_1`），后续 V12 重放到该 schema 时 DROP 不掉旧约束、又 ADD 一条新约束，同一张表出现两条 CHECK，此后改名/删除约束会只命中其一 —— 这是"两套口径漂移"的具体形态，也是 DDL 单一来源原则对新列的必然推论。

**CHECK 约束不是洁癖，是 fail-open 的唯一防线**：`approver_role` 一旦可空而无约束，可能出现两列皆 NULL 的行；`assertCanApprove` 的「`need` 为空则不比对角色」写法会让**任何 ADMIN/USER 都能批这单**（类级门禁只挡 viewer）。约束强制二者恰居其一。

该约束对存量数据成立：所有历史行 `approver_role` 非空、`approver_group_id` 为空（新列默认 NULL），包括 `manager` 那批。

`ADD CONSTRAINT` 无 `IF NOT EXISTS`，需包 `DROP CONSTRAINT IF EXISTS` 以保证迁移可重入（对齐 V7 的 `DROP POLICY IF EXISTS` 处理）。

### 3.3 新建租户路径（必做，否则新租户缺表缺列）

现状（已核实）：新建租户走 `TenantServiceImpl.createTenantSchema()`（`:62-175`，由 `createTenantWithSchema():430` 调用），其中工作流表只有一处入口 —— `:79` 的 `jdbcTemplate.execute(buildWorkflowTableSql(schemaName))`，而该方法（`:352-357`）仅返回 `WorkflowDdl.build(schemaName)`。**`ApproverGroupDdl` 若不接入这里，新租户 schema 里就没有分组两表**。

| 方案 | 做法 | 判定 |
|------|------|------|
| **A. 建租户时直接建表（采纳）** | `createTenantSchema()` 紧邻 `:79` 新增一步 `jdbcTemplate.execute(ApproverGroupDdl.build(schemaName))`，与 `:84` 的 `EvalRegressionReportDdl.build(schemaName)` 同款 | 依赖合法：`ApproverGroupDdl` 落 `common`，`tenant` 白名单**只有** `common`（`check-module-deps.sh:23-39`） |
| B. 只靠启动 runner 补齐 | 不改 `createTenantSchema()` | **不可接受**：runner 是 `ApplicationRunner`，仅启动时跑；`wholeDdlAction`（`SchemaMigrationConfig:259-265`）单 schema 执行、遍历在 `TenantSchemaMigration.run():204`（枚举源 `information_schema.schemata WHERE schema_name LIKE 'tenant_%'`）。故运行中新建的租户**要等下次重启**才补齐。期间两类失败要分开看：分组两表（`approver_group`/`approver_group_member`）缺失时，建组/成员接口与门禁 EXISTS 子查询直接撞 `42P01 undefined_table`；`workflow_approval_task.approver_group_id` 新列缺失（仅当 V12 未并入 `WorkflowDdl` 模板时才会发生，路径 A 建表走 `WorkflowDdl.build()` 本应带上）时，查询该列撞 `42703 undefined_column` |

V12 的列变更由 §3.2 路径 A 覆盖（并入 `WorkflowDdl.TEMPLATE`），**新建租户不再需要事后 ALTER**。故本 spec 的 DDL 落地口径统一为三条路径共用同一份常量：

| 场景 | 触发时机 | 执行内容 |
|------|----------|----------|
| 新建租户 | `createTenantSchema()` | `ApproverGroupDdl.build()` + `WorkflowDdl.build()`（已含新列与 CHECK） |
| 存量租户 | 应用启动 runner | `migrateApproverGroupTables()` 重放 V11（分组两表）；V12 的新列不在本 runner —— 它属于 `workflow_approval_task` 自身结构，由既有 `migrateWorkflowTables()` 重放 `WorkflowDdl` 的 ALTER 段负责，两者不重复建同一张表 |
| 生产非属主 | 启动 runner 因 `must be owner` 降级 warn | DBA 以 superuser 手工补 V11 + V12（见 P5） |

需增加两条断言（按被测对象归属测试类）：① **`WorkflowDdlTest`**：`WorkflowDdl.build()` 产出的 `workflow_approval_task` 段含 `approver_group_id`、不含 `approver_role VARCHAR(64) NOT NULL`、含共享约束名常量，V12 与 `init.sql` 复用同一份共享字面量 —— 锁死路径 A 不回退（被测对象是 `WorkflowDdl`/V12，归 `WorkflowDdlTest`，不放 `ApproverGroupDdlTest`）；② **`ApproverGroupDdlTest`**：`ApproverGroupDdl.build()` 自身**自带** RLS（ENABLE/FORCE + policy）与 GRANT —— 因为 `createTenantSchema()` 自己的 `rlsSql`（`:121-157`）与 `grantSql`（`:160-167`）只覆盖 `rag_document`/`doc_chunk`/`rag_session`/`rag_session_meta` 四张表，**不含任何工作流表**，工作流与分组的 RLS/GRANT 一贯内嵌在 DDL 类里（`WorkflowDdl.TEMPLATE` 同款做法），漏写会得到"表建好但 `company_rag_app` 无权限"的半残租户。

### 3.4 落点与模块归属

| 内容 | 模块 | 理由 |
|------|------|------|
| DDL 常量 `ApproverGroupDdl` | `company-rag-common` | 对齐 `WorkflowDdl`，DDL 单一来源 |
| `ApproverGroup` / `ApproverGroupMember` 实体与 Mapper | `company-rag-workflow` | 与 `WorkflowDefinitionMapper` 同法；`workflow → tenant` 方向合法，门禁改造也在此模块，避免跨模块 |
| `ApproverGroupService` / `ApproverGroupController` | `company-rag-web` | 需同时读 `public.sys_user`（tenant 模块）与租户 schema 分组表；`web → tenant/workflow` 合法 |
| 迁移 Runner `migrateApproverGroupTables()` | `company-rag-bootstrap` | 对齐 `SchemaMigrationConfig.migrateWorkflowTables():405`，复用 `runMigration` + `downgradeFailureReporter` |
| **建租户路径接入** `jdbcTemplate.execute(ApproverGroupDdl.build(schemaName))` | `company-rag-tenant`（`TenantServiceImpl.createTenantSchema()`，紧邻 `:79` 的 workflow 建表） | **必做，否则新租户缺表缺列**（详见 §3.3）。`tenant → common` 是唯一白名单项（`check-module-deps.sh:23-39`：`tenant) echo "common"`），`ApproverGroupDdl` 落在 common 正好合法；同法先例是 `:84` 的 `EvalRegressionReportDdl.build(schemaName)` |
| `WorkflowDdl.TEMPLATE` 增列（V12 内容并入建表语句） | `company-rag-common` | 与 V12 共用同一份列定义与约束名常量，见 §3.2 |

---

## 四、门禁改造（权限级变更）

### 4.1 `assertCanApprove` 改为二分支

```java
private void assertCanApprove(WorkflowApprovalTask t) {
    if (t.getApproverGroupId() != null) {
        // 分组分支：只看分组归属，不看 role —— 组内 admin 与 user 都能批。
        // 依赖落点：门禁在 workflow 模块，ApproverGroupService 在 web 模块（§3.4），
        // workflow → web 违反 R1 —— 故直接注入 ApproverGroupMemberMapper 查成员，
        // 而非调 Service（语义等价，见实施计划 §0.1-3）。
        if (memberMapper.countMembership(t.getApproverGroupId(), currentUserId()) == 0) {
            throw new ForbiddenException("非该审批分组人员，无权审批");   // 403
        }
        return;
    }
    // 原 role 分支：逐字不动，内置图与全部存量任务行为不变（G5）
    ...
}
```

**fail-closed 要求（实现必须逐条满足）**：

1. 分支选择只看 `approver_group_id` 是否为空，**不看角色是否为空**；
2. 分组分支内，「分组不存在」「分组属他租户」「成员关系查不到」「当前用户未登录」四者**一律 403**，**绝不回落到 role 分支**；
3. `isMember` 的 SQL 必须带 `tenant_id = current_tenant_id()` 条件（RLS 之外的纵深防御，对齐 `approve` 的 `assertOwned` 口径）；
4. **分组归属判定只允许走「当前租户 schema + RLS」这一条路**：分组存在性查询与成员查询一律经当前租户 schema 下的 `approver_group` / `approver_group_member`（RLS 生效），**查不到即 403，禁止跨 search_path 直查或先查 public 再回落**。加重因素：`approver_group.id` 是各租户 schema 内独立的 BIGSERIAL，**不同租户天然存在同 id 的不同分组**，`assertOwned` 的租户比对与 RLS 是两道纵深防御，查询语义本身必须保证「id=7 永远按当前租户解释」。**无 TenantContext 的线程不在本节语义范围内**：`TenantSchemaInterceptor` 场景 3（`:132-135`）对非系统模式 Mapper 直接抛 `IllegalStateException` 拒绝执行（该 Mapper 不在 `SYSTEM_MODE_MAPPERS` 白名单），fail-closed 发生在**拦截器层（表现为 500）**，根本到不了分组查询——这是刻意设计（源码注释：拒绝用"表不存在"掩盖上下文丢失）。**门禁实现严禁 catch 该异常转 403**，否则把上下文丢失的真实故障洗成权限拒绝；该行为的回归已由 `TenantSchemaInterceptorTest` 覆盖，门禁测试不重复；
5. 三个入口 `approve`(`:102`) / `reject`(`:124`) / `resumeRetry`(`:150`) 共用该方法，改造一处即全覆盖。已全文件检索确认 `assertCanApprove` 仅这三个调用点，**无第四处绕过**；
6. 分组分支同样需要「当前用户已登录」的前置判定 —— 原方法开头 `:259-261` 的 `current == null || isBlank → 403` 只校验了 role，分组分支依赖的是 user id，**必须独立校验 id 非空**。注意：分组分支**不复用**该段 role 非空校验（分组任务本就无 role），但也不能因为分组分支不看 role 就跳过其 fail-closed 意图 —— userId 缺失同样 403。

### 4.2 建单侧

`WorkflowInstanceService` 两处 `createTask(..., registry.approverRoleOf(graphId, node), ...)`（`:131`、`:165`）改为传递「审批目标」——角色或分组 id 二选一：

- 图节点声明了 `config.approverGroup` → 建单写 `approver_group_id`，`approver_role` 留 NULL；
- 未声明 → 走原 `approverRoleOf` 路径，`approver_group_id` 留 NULL。

**实现提示（避免只配 group 的单落成 `manager`）**：`WorkflowGraphRegistry` 与既有 `approverRoleOf` 并列新增 `approverGroupOf(graphId, nodeId)`，`GraphDef` 新增 `nodeApproverGroups()`（默认空 Map，默认方法不破坏内置图实现）；DSL 编译侧从 `NodeSpec.config.approverGroup` 读取，键名一律引用新增的共享常量 `CONFIG_APPROVER_GROUP`（与既有 `CONFIG_APPROVER_ROLE:25` 并列；该常量现为 `private`，需放开可见性或抽到 DSL 常量位，按三个调用点的实际模块确定 —— 校验侧与编译侧同在 `company-rag-workflow`，删组反查在 `company-rag-web`，`web → workflow` 合法故可共用），**不得在编译侧/校验侧/删组反查三处各写字面量 `"approverGroup"`**。`createTask` 侧**判定顺序固定为「先 group 后 role」**——先取 `approverGroupOf`，非空即写 `approver_group_id` 并**完全跳过** `approverRoleOf`（否则缺省返回 `manager` 的旧逻辑会把只配 group 的节点填上幽灵角色，触发 §4.1 分支歧义）。该顺序在 §7 边界用例锁死：节点只配 `approverGroup` → 建单 `approver_role` 必须为 NULL。

**`config.approverGroup` 存组 id（数字），不存组名**（已确认）。理由：组改名不断链；存名会让改名后的已发布定义指向不存在的分组，分组分支查不到 → 全员 403 → 单子卡死（**注意：分组分支不给 admin 开后门，平台 admin 非成员同样 403，无超管兜底**，解卡只能靠数据修复或后续改派能力）。代价是 `spec_json` 里可读性差，由保存期校验（本节末）与运行时 403 的**错误文案给出组名**来补，例如「审批分组不存在：id=7」。

**连带必改（不改则画布产出的定义无法保存）**：规则 3 现在要求 `interrupt` 节点**必须**声明 `approverRole`（`GraphSpecValidator.java:137-143`，常量 `CONFIG_APPROVER_ROLE` 在 `:25`）。V12 之后二者恰居其一才是合法状态，故规则 3 必须改写为：

```
interrupt 节点：approverRole 与 approverGroup 至少声明一个；
               两者同时为空 → 报错（保持原 fail-closed 意图：无人可领的审批单不允许存在）
               两者同时非空 → 报错（对应 V12 的 chk_wf_appr_target，保存期即拦截，不留到建单期撞约束）
               「配了」的判据：非 null 且 String.valueOf 后非空白 —— 空串/纯空格算没配，
               否则一个空字符串就能绕过本规则
```

**空白值口径必须三处一致**：校验器 `isPresent()`（空白=没配）、编译侧 `asGroupId()`（`trim()` 后为空 → 视为未配，落 role 分支）、DB 的 `chk_wf_appr_target`（只看 NULL，不看空串 —— 空白值在校验器已被拒，永远到不了 DB）。三者不一致会出现「校验器放行、编译落 role 分支填 `manager`」的静默错配。

原规则的注释「否则审批任务无人可领（fail-closed 角色校验失效）」的意图完整保留 —— 注意该意图在 `approver_role` 可空后**变得更重要**：正因为列可空了，"两个都没配"才从"被 NOT NULL 挡住"变成"必须靠校验器挡"。规则 3 与 V12 的 CHECK 是同一意图的两道防线，缺一不可。

`GraphSpecValidator` 的现有测试需补：只带 `approverGroup` 通过、只带 `approverRole` 通过（回归）、两者都无失败、两者都有失败。

**分组 id 存在性校验的落点**：不放进 `GraphSpecValidator`（会给这个纯结构校验器引入 DB 依赖），改放 `WorkflowDefinitionService` 的保存流程里单独一步 —— 该校验器与分组 Mapper 同在 `company-rag-workflow`，无跨模块问题；校验器保持零 DB 依赖，错误同样以 `R<T>` 的校验失败语义返回。


### 4.3 待办列表

`GET /api/approvals` 保持既有语义，新增可选参数：

```
GET /api/approvals                  → 分组任务只对「我是其成员」的可见；角色任务行为不变
GET /api/approvals?groupId=7        → 上述基础上再收敛到指定分组
```

实现为一次 SQL 查询（EXISTS 子查询，非 JOIN）：`approver_group_id IS NOT NULL` 的任务，要求当前用户在 `approver_group_member` 内。

**两个必须注意的现状约束**：

| # | 事实 | 对实现的影响 |
|---|------|--------------|
| 1 | `listPending` 现在用 `LambdaQueryWrapper` 手写条件（`:204-208`），`role != null` 时才 `eq(approver_role, role)` | 成员过滤无法用 LambdaQueryWrapper 表达（需跨表），**必须改成 Mapper 里的 `@Select` 手写 join**，并把现有 `tenantId` + `status` + 可选 `role` 三个条件原样保留。**现状无分页、无排序**（已核实全量返回，分页仅 `history` 有），改写时保持同等语义即可，**不顺手补分页/排序**（超范围） |
| 2 | 前端 `approval-center.html:598` 调 `/api/approvals` **不传 role**，故当前 `role` 恒为 null、不加角色条件 | 分组任务（`approver_role` 为 NULL）在现状下会**无条件返回给所有人** —— 故 G4 的过滤是**上线即必须生效**的逻辑，不能做成"仅在传了 groupId 时才过滤"，否则分组任务一上线就全员可见 |

**成员过滤用 EXISTS，不用 JOIN**：

```sql
AND ( t.approver_group_id IS NULL
      OR EXISTS (SELECT 1 FROM approver_group_member m
                 WHERE m.group_id = t.approver_group_id
                   AND m.user_id  = #{currentUserId}) )
```

理由：① 语义自明——存在成员行即可见，**不依赖** `UNIQUE(group_id, user_id)` 索引继续存在（JOIN 的正确性会把该唯一索引变成隐式前提，索引一旦被改动就静默产生重复行）；② 与 §4.1 第 4 条同口径：走当前租户 schema + RLS，不跨 search_path。

补充语义：当调用方**显式传了 `role`** 时，分组任务（`approver_role IS NULL`）会被该条件排除。这是可接受的 —— 按角色筛选与按分组筛选语义互斥，但需在 `api-contracts.md` 写明，避免被当成漏单。

**影响面**：`GET /api/approvals` 同时喂审批中心的「发布审批」与「流程审批」两个 Tab（`approval-center.html:591`）。发布审批走 role 分支（`approver_group_id` 恒为 NULL），过滤逻辑对其无影响；新过滤只作用于分组任务。


---

## 五、接口

`ApproverGroupController`（`company-rag-web`），统一 `R<T>`（铁律 R4），`X-Tenant-Id` 必填校验复用现有 `requireTenantHeader` 写法。

```
GET    /api/approver-groups                  本租户分组列表（含成员数）
POST   /api/approver-groups                  建组：{ name }
PUT    /api/approver-groups/{id}             改名
DELETE /api/approver-groups/{id}             删组（同事务级联删成员）
GET    /api/approver-groups/{id}/members     成员列表（含 username / 显示名 / role）
PUT    /api/approver-groups/{id}/members     全量覆盖式设置成员：{ userIds: [] }
GET    /api/approver-groups/candidate-users  本租户可选用户（已排除 viewer，见风险 P3）
```

鉴权 `@PreAuthorize("hasRole('ADMIN')")` —— 分组是管理动作，与 `UserController` 的 create/update/delete 同档。

**待办的读接口不额外收紧**：`GET /api/approvals` 沿用类级 `hasAnyRole('ADMIN','USER')`，收紧在 SQL 过滤里做。

被引用中的分组允许改名（id 不变，不断链）。删除的处置分两类引用，**反查两类、后果不同、分别提示**：

| 类别 | 反查 | 删除后果 | 处置 |
|------|------|----------|------|
| A. 定义引用 | 见下段实现约束 | 后续建单走「分组不存在 → 403」，流程走不下去，但**可恢复**（建新组、改定义指向新 id） | 返回引用清单，前端二次确认后**允许删**（不硬拦——硬拦会让业务人员无法先建新组再迁移定义） |
| B. 存量 PENDING 任务引用 | `workflow_approval_task WHERE status='PENDING' AND approver_group_id=?` | **不可恢复的死单**：级联删成员后这些任务 `isMember` 恒 false → 原审批人全 403；新建同名组是新 id，救不了指向旧 id 的任务；已核实全仓**无任何改派/强制审批入口**（`WorkflowApprovalController` 仅 list/approve/reject/resume-retry/history 五端点，检索 transfer/reassign/forceApprove 零命中），任务永久卡 PENDING，实例永远 resume 不了 | **硬拦**：存在 PENDING 引用时 `DELETE` 直接 409，响应里列出卡住的 taskId/instanceId 清单，提示"先由组内成员处理完这些待办，或等本 spec 后续改派能力" |

B 类硬拦是**当前无改派能力下的最小安全解**：不提供改派接口可以接受（发生频率低、有绕行手段——组长把原审批人重新拉进同 id 分组即可恢复，前提是删组被拦住、组没删成），但"删组静默制造死单"不可接受。改派接口（`PUT /api/approvals/{id}/reassign`，ADMIN 限定 + 目标组校验）登记为后续独立立项，不在本 spec 范围。

**B 类硬拦同样约束成员变更**：`PUT /{id}/members` 全量覆盖时，对被**移出**的成员，若其名下存在 `instance_id` 关联本分组且 status='PENDING' 的任务，不能简单放行——但注意 B 类死单的真正成因是**组内无任何剩余成员**（只要还剩至少一个成员，任务仍可见可批，被移出者失去权限是正常语义）。故 members 覆盖的校验规则定为：**移除后组成员不得为空**（至少保留 1 人），否则 409。这是「清空成员」这一危险操作的最小防线，也与 §7 边界用例「userIds 为空数组」的预期一致（拒绝而非清空）。

A 类引用反查的实现约束：`workflow_definition.spec_json` 是 TEXT 列，interrupt 节点的 `approverGroup` 深嵌在 JSON 数组里，Postgres 侧不便直接索引。采纳**服务层反序列化后判定**：`selectAllForTenant()` 取出本租户全部定义，遍历 interrupt 节点比对 id。定义数量为本租户级（`WorkflowDefinitionService` 的分页实现即按此假设），故全量遍历可接受；解析失败的脏定义按「无法判定 = 保守视为可能被引用」计入清单并标注解析异常，不得静默跳过。**解析方式限定为轻量 JSON 树遍历**（Jackson 读 `nodes[]`，过滤 `type=="interrupt"`，取 `config.approverGroup`），**不做完整 DSL 编译**（不校验、不建图），避免删组接口背上校验器的失败语义、也为定义数量未来增长留余量。

---

## 六、前端

### 6.1 必改前置：解绑 `canApproveDoc`（否则 G2 整体不可用）

现状（已核实）：

| # | 事实 | 证据 |
|---|------|------|
| 1 | `canApproveDoc = isAdmin \|\| role === 'manager'`，而 role 取值域无 `manager`，故实际等价于 `isAdmin` | `approval-center.html:366` |
| 2 | doc Tab 与 flow Tab 均 `v-if="canApproveDoc"` | `:126`、`:204` |
| 3 | 待办加载同样被守卫：`if (canApproveDoc) loadDocPending()` | `:835` |
| 4 | 「📚 文档管理」头部按钮同被该判断挡住 | `:30` |

后果：业务 `user` 进审批中心**看不到任何 workflow 审批 Tab**（只剩 tool/toolGraph），§4.3 的 SQL 成员过滤与 §7 门禁测试全部通过也无法达成 G2 —— Service 层测试验证的是"直接调 API 能批"，不是"用户看得到、点得到"。这是典型的"测试绿但功能不可用"，必须与门禁同批落地。

**改法（采纳：Tab 可见性与角色彻底解绑，可见性由后端过滤决定）**：

- doc / flow 两个 Tab 与「文档管理」按钮改为对所有非 viewer 可见（`role !== 'viewer'`，与 `index.html:135` 上传按钮同判断）；viewer 本就进不了审批接口（P3），保留其不可见可少一次必然 403 的请求；
- **不再引入 `hasGroupTask` 之类的前端预判**：分组归属只有后端 join 知道，前端再算一份就是第三个角色/归属来源，正是 §1.4 否决双轨的同款病灶。前端拿到的 `GET /api/approvals` 返回什么就展示什么，空列表即"无待办"；
- approve/reject 按钮不再按角色隐藏，点击后以接口返回为准（403/409 走既有错误提示）。

**前端回归锁**：web 模块新增 `ApprovalCenterUiGuardTest`（JUnit 从 classpath 读 `templates/approval-center.html`，对齐 `WorkflowDdlTest` 的字符串守卫风格），断言：`:126`/`:204` 两个 Tab 的 `v-if` 不含 `canApproveDoc`；文件中不再出现 `role === 'manager'`。该测试进 §7 窄命令。

### 6.2 管理页分组卡片

`index.html:129` 的 `👤 用户` 按钮改为 `🛠 管理`（保持 `v-if="role === 'admin'"`），其 tab 内新增「审批分组」卡片：

- 分组列表：名称、成员数、操作（改名 / 删除 / 成员管理）
- 建组对话框：仅一个 `name` 输入框（无角色字段 —— 这是 §1.4 的直接体现）
- 成员管理：多选穿梭框，候选人来自 `candidate-users`；清空成员会被后端 409（§5 B 类派生规则），前端把 409 文案直接展示
- 删除二次确认：分别展示 A 类（定义引用，可继续）与 B 类（PENDING 任务引用，直接 409 不可删）两类清单（对应 §5 末段）

`approval-center.html` 待办列表上方加分组下拉筛选，不选即维持现状。

沿用该页已有的 `apiRequest(url, options)` 封装（`index.html:728`：内部注入 `X-Tenant-Id` + Bearer，**直接返回已解析 json**，判成功用 `json && json.code === 200`，取数据 `json.data`）。**不要用 `approval-center.html` 的 `authHeaders()` + `AuthClient.apiFetch` 写法** —— `index.html` 内没有 `authHeaders()` 函数，照抄会 ReferenceError；两页请求封装不可互抄。加载中显示「—」而非演示数字（对齐 `admin.html` 的既有注释要求）。

---

## 七、测试

窄命令，不跑全仓：

```bash
mvn -o -pl company-rag-common test -Dtest='ApproverGroupDdlTest,WorkflowDdlTest' -Dsurefire.failIfNoSpecifiedTests=false
mvn -o -pl company-rag-workflow -am test -Dtest='WorkflowApprovalGroupGateTest,GraphSpecValidatorTest,WorkflowDefinitionServiceTest' -Dsurefire.failIfNoSpecifiedTests=false
mvn -o -pl company-rag-web -am test -Dtest='ApproverGroupServiceTest,ApprovalCenterUiGuardTest' -Dsurefire.failIfNoSpecifiedTests=false
```

（`-pl` 带 `-am` 时 `-Dtest` 会作用到上游模块，无匹配即 BUILD FAILURE，故必须带 `-Dsurefire.failIfNoSpecifiedTests=false`。）

| 测试 | 正常 | 边界 | 异常 |
|------|------|------|------|
| `ApproverGroupDdlTest` | 两表建表语句、RLS/GRANT 模板、唯一索引名均存在，且与 `V11` 逐字段一致 | 索引名带 schema 前缀（跨 schema 不撞名） | — |
| `WorkflowDdlTest`（补现有类） | `WorkflowDdl.build()` 的 `workflow_approval_task` 段含 `approver_group_id` 共享列字面量与 `chk_wf_appr_target` 共享约束名；V12 与 `init.sql` 复用同一份共享字面量 | `WorkflowDdl.build()` 幂等重放（DROP CONSTRAINT 先行） | 段内不再出现 `approver_role VARCHAR(64) NOT NULL` |
| `ApproverGroupServiceTest` | 建组 / 改名 / 删组（无引用时）级联删成员 / 覆盖式设置成员 | 同名重复；name 空 | userIds 为空数组 → 409（§5 组成员不得为空）；删组时存在 PENDING 任务引用 → 409 并列出 taskId；删组时仅存在定义引用 → 返回清单允许删；成员含**他租户用户**被拒；`X-Tenant-Id` 缺失被拒；含 viewer 被拒 |
| `ApprovalCenterUiGuardTest`（新增，§6.1 回归锁） | doc/flow Tab 的 `v-if` 不含 `canApproveDoc` | 文件中不再出现 `role === 'manager'` | — |
| `WorkflowApprovalGroupGateTest` | 组内 user 与组内 admin 均能批；第一人批后第二人 409（G2/G3） | 组内仅一人；`approver_group_id` 为 NULL 走原 role 分支（G5） | 非成员 403；分组不存在 403；当前用户 id 为空 403；admin 非成员同样 403（分组分支无超管兜底，§4.2）；**均不得回落 role 分支**（G6）。**注**：「分组属他租户不命中」（§4.1-4）单测证不了 —— mapper 是 mock，「不存在」与「他租户」都塌缩成 countMembership=0，属假绿；该条由 SQL 串守卫（成员 SQL 含 `current_tenant_id()` 且禁 `public.approver_group`）+ 真机跨租户同 id 分组用例覆盖 |
| `GraphSpecValidatorTest`（补现有类） | interrupt 只带 `approverGroup` 通过；只带 `approverRole` 通过（回归） | — | 两者都无 → 失败；两者都有 → 失败 |
| `WorkflowDefinitionServiceTest`（补现有类） | 保存带合法 `approverGroup` 的定义通过 | 分组属于本租户但已被删除后再保存 → 拒绝 | 引用他租户分组 id → 拒绝（不得因 RLS 查不到而静默放行） |

`ApproverGroupDdlTest` 覆盖 V11（分组两表）；V12 与 `init.sql` 的结构守卫归 `WorkflowDdlTest`（被测对象是 `WorkflowDdl` 的 `workflow_approval_task` 段，见 §3.3 断言 ①）。

---

## 八、风险登记（数据库 / 权限，必须逐条落地）

| 编号 | 风险 | 处置 |
|------|------|------|
| **P1** | `assertCanApprove` 是审批**唯一**业务门禁，本次改造属权限级变更 | §4.1 六条 fail-closed 要求逐条实现并被 `WorkflowApprovalGroupGateTest` 的异常例覆盖（**第 4 条「跨租户同 id 分组不得命中」例外**：mapper 为 mock，「不存在」与「他租户」都塌缩成 `countMembership=0`，单测属假绿，故该条由成员 SQL 串守卫（含 `current_tenant_id()` 且禁 `public.approver_group`）+ 真机跨租户同 id 分组用例覆盖，见 §7 表注；无 TenantContext 场景**不在门禁测试覆盖范围**，由 `TenantSchemaInterceptorTest` 既有回归兜底，且门禁严禁 catch 拦截器异常转 403）；原 role 分支逐字不动，且其现有测试 `WorkflowApprovalServiceTest` 保持不动 —— 该测试继续通过本身就是 G5（存量行为不变）的回归保障 |
| **P2** | `approver_role` 放开 NOT NULL 后，若两列皆 NULL 则任何 ADMIN/USER 可批（fail-open） | V12 的 `chk_wf_appr_target` CHECK 强制二者恰居其一；DDL 守卫测试断言该约束存在 |
| **P3** | `viewer` 入组无效：`WorkflowApprovalController:23` 类级门禁使其连审批接口都进不去，业务人员会误以为「塞了人就能批」 | `candidate-users` 直接过滤掉 viewer；成员列表若历史遗留 viewer 则标灰提示 |
| **P4** | `user_id` 指向 `public.sys_user`，跨 schema 外键无法约束「该用户属本租户」，可把他租户用户塞进本租户分组并在成员列表泄露其用户名 | 服务层写入前**必须**校验 `sys_user_tenant_rel` 含本 `tenant_id`；RLS 只护本 schema 行，护不住该语义 |
| **P5** | 生产以非表属主的 `company_rag_app` 启动时，V11/V12 的 DDL 因 `must be owner` 降级为 warn、结构不落地，接口随即 `relation does not exist` | **单一口径：runner 重放为主，非属主时 DBA 手工补**。默认路径是启动 runner 自动重放 V11/V12（§3.3 表第 2 行），无需人工；仅当 `downgradeFailureReporter` 记录了 `must be owner` 降级（生产以 `company_rag_app` 身份启动）时，才由 DBA 以 superuser 手工执行同一份 V11/V12（Flyway 已 exclude）。两者执行的是同一份 SQL，不存在"谁负责建表"的职责分歧。手工执行按 V7 同格式登记进 `deploy-log.md`。**注意**：新租户走 `createTenantSchema()` 建表（§3.3 路径 A），**不受本条影响** —— 该路径本就在建 `rag_document`/`workflow_*` 等表，身份具备 CREATE 权限，加分组两表不引入新权限前提；且其 `grantSql` 在建表之后执行（`TenantServiceImpl:167`），其中 `GRANT ... ON ALL TABLES IN SCHEMA`（`:162`）是本批新表获得 DML 授权的主因；`ALTER DEFAULT PRIVILEGES`（`:163-164`）只对之后新建的表生效，是兜底而非主因。`ApproverGroupDdl` 自带的表级 GRANT（§3.3 断言 ②）是第三层，三者互不替代。 |
| **P6** | 删除分组或被清空的分组关联存量 PENDING 任务 → 不可恢复死单（无改派入口，已实证） | §5：删组时存在 PENDING 引用 → 409 硬拦；members 覆盖后组成员不得为空；仅定义引用（可恢复）→ 清单 + 二次确认允许删。改派接口登记为后续独立立项 |
| **P7** | 改用户 role 造成角色漂移 —— 本方案下**不再有该风险**（分组不存角色），但用户被**移出租户**（删 `sys_user_tenant_rel`）后其成员行仍在 | 成员校验在**读时**也做一次租户归属（`isMember` 联查 `public.sys_user_tenant_rel`），否则退化为「幽灵成员」。跨 schema join 的仓库级依据：`TenantSchemaInterceptor`（每次 MyBatis 查询前在当前连接 `SET search_path TO <schema>, public`，`:116`）+ `TenantMyBatisPlusConfig:42-52` 的 `ignoreTable` 已豁免 `sys_user`/`sys_user_tenant_rel`（不追加 tenant_id 条件），故普通 Mapper 路径 join public 表天然可行且不会被行级条件误伤 |
| **P8** | `manager` 缺省值缺陷（§1.3）本次不修，新 DSL 定义若漏配 `approverGroup` 仍会落入 | 已确认接受；画布产出的定义强制带 `approverGroup`，故新链路不再产生 `manager` 单 |

---

## 九、实施顺序

1. `ApproverGroupDdl`（含 RLS/GRANT）+ `WorkflowDdl` 列变更与共享常量 + `V11`/`V12` + `ApproverGroupDdlTest` 守卫测试（红灯 → 绿灯）
2. `TenantServiceImpl.createTenantSchema()` 接入 `ApproverGroupDdl.build()`（§3.3 路径 A）—— **与第 1 步同批**，否则期间新建的租户缺表缺列
3. 实体 / Mapper / `ApproverGroupService` + 服务测试（含 P4 越权成员拒绝、§5 两类删组引用与成员非空校验）
4. `ApproverGroupController` + `api-contracts.md` 登记
5. 建单侧 `approverGroupOf` 透传（先 group 后 role，§4.2）+ `assertCanApprove` 分支 + 门禁测试
6. `listPending` 分组过滤（EXISTS 写法，§4.3）
7. `approval-center.html` 解绑 `canApproveDoc`（§6.1）+ `ApprovalCenterUiGuardTest` 红灯 → 绿灯 —— **必须先于或同批于分组任务上线**，否则 G2 不可用
8. 前端管理页分组卡片 + 审批中心分组筛选
9. `deploy-log.md` 登记（含 P5 的 DBA 手工执行项）

画布 spec（spec A）在 1–7 落地后启动，其 interrupt 面板直接消费 `GET /api/approver-groups`。
