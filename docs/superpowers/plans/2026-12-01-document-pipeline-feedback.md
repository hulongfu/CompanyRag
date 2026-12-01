# 文档管道前端反馈闭环 — 实施计划

Spec: `docs/superpowers/specs/2026-12-01-document-pipeline-feedback-design.md`（v3，用户已复核通过）
验证策略：窄范围——只跑改动/新增的测试类（`mvn -o -q -pl <module> test -Dtest=<类>`）+ 前端 `node --test`；不跑全仓套件。
起点：工作区干净，HEAD `e2301da`（仅 spec v3 提交）。本计划只改代码与契约文档，不改数据库、不新增静态资源。

> **v2 修订（2026-12-01 11:05，第三轮自审）**：新增 F1–F5 五个致命项与 W1–W7 七个警告项的落地说明。核心是 `/status` 返回体字段与前端状态函数不匹配（会让整个进度反馈失效），以及 `loadPureFunctions` 参数化漏改内部调用导致双页测试假绿。修订点已写入 Task 2/5/6/7/8/9、验证收口与风险点 14–21。

## 改动清单

| 文件 | 改动 |
|---|---|
| `company-rag-document/.../pipeline/DocumentStatusVO.java`（新增） | 显式字段清单（不含 `filePath`），带 `publishStatus`/`taskId`/`pipelineStatus`/`errorStep`/`errorMsg`/`retryCount` |
| `company-rag-document/.../pipeline/DocumentPipelineService.java` | 加 `List<DocumentStatusVO> listStatuses(Long tenantId)` |
| `company-rag-document/.../pipeline/DocumentPipelineServiceImpl.java` | 实现两次查询装配 + 空 `docIds` 守卫 + 1:1 取最新 + `publishStatus` 终态时 `status=-1` 回落 + **保留 `orderByDesc("create_time")`** |
| `company-rag-document/.../pipeline/PipelineStepExecutorTemplate.java` | 构造器加 `DocumentMapper`；新增 `syncDocState` 私有方法；`fail()`/`success()` 对称调用 |
| `company-rag-document/.../entity/Document.java` | `:23` 注释 `3-失败` → `-1-失败` |
| `company-rag-web/.../controller/DocumentController.java` | `list()` 改返回 `R<List<DocumentStatusVO>>`；新增 `applyErrorMsgPolicy` 并应用于 `list()` 与 `status()` |
| `.gientech/harness/api-contracts.md` | `:73-78` 同步 `R<List<DocumentStatusVO>>`、角色脱敏策略，并订正 `:76-77` 的分页失真 |
| `company-rag-document/src/test/.../pipeline/DocumentStatusListTest.java`（新增） | 租户过滤、空集合守卫、1:1 取最新、孤儿过滤、`status` 回落 |
| `company-rag-document/src/test/.../pipeline/PipelineStepExecutorTemplateTest.java` | 构造补 `documentMapper`；追加 `syncDocState` 对称性断言 |
| `company-rag-document/src/test/.../pipeline/ResumeVectorizeTest.java` | 构造补 `documentMapper`（`:81`） |
| `company-rag-document/src/test/.../pipeline/DocumentPublishApprovalPipelineIT.java` | 构造补 `documentMapper`（`:218`） |
| `company-rag-web/src/test/.../controller/DocumentControllerStatusTest.java`（新增） | list 委托、fail-closed、VIEWER 脱敏两端点、截断长度 |
| `frontend-tests/src/pure-module.js` | `loadPureFunctions` 参数化（**含内部 `extractPureBlock(html)` 传参**）；新增 `DOCUMENTS_HTML_PATH` 与 `DOC_STATUS_EXPORTED` |
| `frontend-tests/test/document-status-frontend.test.js`（新增） | 两页同一组状态判定断言 + 两页语法守卫 + 参数生效守卫 + `/status` 适配断言 |
| `company-rag-web/src/main/resources/templates/index.html` | `:457-459` 组合映射 + `:460` 重跑；`:1474-1482` 上传步骤条；轮询集；锚点内新增纯函数 |
| `company-rag-web/src/main/resources/templates/documents.html` | `:39-40` 组合映射 + 操作列重跑；`loadDocs():115-119` 补轮询；新增 `FRONTEND-PURE` 锚点 |

## 前置决策（已定，实施时不再讨论）

1. **方案 A**：新增 VO，两次查询在 Java 侧装配；前端两模板各写一份逻辑。不写 SQL JOIN（避开租户 schema 动态表名 + RLS 组合风险），不抽 `static/` 共享 JS（与 CDN spec 边界交叉）。
2. **装配查询用字符串列名 `QueryWrapper`**，不用 `LambdaQueryWrapper`。先例：`clearErrors`（`PipelineStepExecutorTemplate.java:311-316`）注释明确"lambda 缓存依赖在纯 Mockito 单测未注册会抛 `can not find lambda cache`"；`reconcilePublished`（`DocumentPublishServiceImpl:129-132`）同样是字符串列名。本轮新增查询全用字符串列名，保证单测不依赖 DB 启动。
3. **1:1 取 `create_time` 最大一条**：表无 `document_id` 唯一约束（仅代码约定），装配用 `toMap` 合并函数显式取最新。
4. **权限边界不动**：`@PreAuthorize` 一个不改。错误详情脱敏在数据面做——因为 `/list` 无注解（viewer 可达）、`/status` 显式允许 viewer，只改 `/list` 无效。
5. **轮询上限是前端常量 `DOC_POLL_MAX_ATTEMPTS=100`，放 `FRONTEND-PURE` 锚点内，按 taskId 独立计数**。项目无 `/api/config` 下发端点，不引入后端 `@Value` 配置（那要新增下发链路，超出范围）。
6. **不改删除保护 409**：`publishStatus=PUBLISHING` 的失败文档仍删不掉，只在 UI 给说明文案。
7. **`update_time` 顺手补**：全仓无 `MetaObjectHandler`、DB 无 `ON UPDATE`，该列本来就从不刷新且无消费方；`syncDocState` 自己 set 即可，**不声称修复全局**，不为此加迁移。
8. **不改管道状态机**：`markRejected/markExpired` 不动；审批终态的 `doc.status` 只在 VO 装配层回落到 `-1`，不改库。
9. **`/status` 与 `/list` 是两个不同的 VO，必须显式适配**：`PipelineStatusVO.java:10` 的字段名是 `status`，`DocumentStatusVO` 是 `pipelineStatus`；`Document.status` 是 ETL 粗粒度（0/1/2/-1），**绝不能**在 `combineStatus` 里写 `vo.pipelineStatus || vo.status` 兜底（会把 `1` 当管道态渲染成"1"）。统一在轮询路径调 `adaptStatus(res, taskId)` 转成标准形状，`combineStatus` 只认 `pipelineStatus`。

---

## 任务顺序（TDD）

### Task 1 — 红：`DocumentStatusListTest`（新增）

新建 `company-rag-document/src/test/java/com/company/rag/document/pipeline/DocumentStatusListTest.java`，`@ExtendWith(MockitoExtension.class)`，mock `DocumentMapper` / `DocumentPipelineStateMapper`。仿 `ResumeVectorizeTest.java:86` 显式构造 `new DocumentPipelineServiceImpl(documentMapper, stateMapper, null, null, null)`——构造器由 `@RequiredArgsConstructor` 按 5 个 final 字段生成（`DocumentPipelineServiceImpl.java:37-43`），`listStatuses` 只碰前两个依赖，`@Value` 的 `fileTempDir` 不参与，无需注入。在 `@BeforeEach` 里构造 `service` 字段。

用例（每个都应在实现前红）：

1. `listStatusesShouldFilterByTenant`：mock `documentMapper.selectList(any())` 返回本租户 2 条 doc；`stateMapper.selectList(any())` 返回对应 2 条 state；断言结果 2 条且 `taskId` 正确。再用 `ArgumentCaptor<QueryWrapper>` 捕获两次 `selectList` 的 wrapper，断言其 `getSqlSegment()` 含 `tenant_id =`——把租户过滤固化在查询条件上（service 不做二次过滤）。**已实测**：MP 3.5.9 纯 JDK 环境 `getSqlSegment()` 返回 `(tenant_id = #{ew.paramNameValuePairs.MPGENVAL1})`，断言成立，无需 TableInfo/Spring 上下文。
2. `listStatusesShouldReturnEmptyAndSkipStateQueryWhenNoDocs`：**#1 守卫**——`documentMapper.selectList` 返回 `Collections.emptyList()`；断言结果空，且 `verify(stateMapper, never()).selectList(any())`。
3. `listStatusesShouldKeepLatestStateWhenDuplicateDocumentId`：同一 document_id 两条 state（`createTime` 一早一晚，乱序入 list）；断言取晚的那条的 `taskId`/`status`。
4. `listStatusesShouldIgnoreOrphanState`：state 里有一条 document_id 不在 docIds 中；断言不出现在任何 VO（固化 #7）。
5. `listStatusesShouldFallBackStatusToMinusOneOnApprovalTerminal`：doc 的 `publishStatus=REJECTED`（另一条 `EXPIRED`）；断言 VO `status == -1`，正常 doc 保留原值。
6. `listStatusesShouldMapNoStateDocToNullPipeline`：doc 无 state；断言 `pipelineStatus == null`、`taskId == null`。
7. `listStatusesShouldOrderByCreateTimeDesc`：捕获 `documentMapper.selectList` 的 wrapper，断言 `getSqlSegment()` 含 `ORDER BY create_time DESC`（防 W1 顺序回归）。

跑 `mvn -o -q -pl company-rag-document test -Dtest=DocumentStatusListTest` → 编译失败（`listStatuses` 不存在）= 红。

### Task 2 — 绿：`DocumentStatusVO` + `listStatuses`

- 新增 `DocumentStatusVO.java`（`com.company.rag.document.pipeline` 包，`@Data`）：`id, fileName, fileType, fileSize, chunkCount, publishStatus, status, taskId(UUID), pipelineStatus(String), step, errorStep, errorMsg, retryCount, createTime, updateTime`。**逐字段手写，不含 `filePath`**。
- `DocumentPipelineService` 加方法签名与 Javadoc（说明跨租户过滤、空集合返回空）。
- `DocumentPipelineServiceImpl` 实现：

```java
@Override
public List<DocumentStatusVO> listStatuses(Long tenantId) {
    List<Document> docs = documentMapper.selectList(
            new QueryWrapper<Document>()
                    .eq("tenant_id", tenantId)
                    .orderByDesc("create_time"));   // 与 DocumentParseServiceImpl:161 保持一致，勿丢
    if (docs == null || docs.isEmpty()) {
        return Collections.emptyList();   // MP 3.5.9 in(empty) → IN () → PostgreSQL 语法错误
    }
    List<Long> docIds = docs.stream().map(Document::getId).toList();
    List<DocumentPipelineState> states = stateMapper.selectList(
            new QueryWrapper<DocumentPipelineState>()
                    .eq("tenant_id", tenantId)
                    .in("document_id", docIds));
    Map<Long, DocumentPipelineState> byDoc = states.stream().collect(Collectors.toMap(
            DocumentPipelineState::getDocumentId, Function.identity(),
            (a, b) -> {
                LocalDateTime ta = a.getCreateTime(), tb = b.getCreateTime();
                return (ta != null && (tb == null || !ta.isBefore(tb))) ? a : b;
            }));
    return docs.stream().map(doc -> {
        DocumentStatusVO vo = new DocumentStatusVO();
        vo.setId(doc.getId());
        vo.setFileName(doc.getFileName());
        vo.setFileType(doc.getFileType());
        vo.setFileSize(doc.getFileSize());
        vo.setChunkCount(doc.getChunkCount());
        vo.setPublishStatus(doc.getPublishStatus());
        vo.setCreateTime(doc.getCreateTime());
        vo.setUpdateTime(doc.getUpdateTime());
        vo.setStatus(("REJECTED".equals(doc.getPublishStatus())
                || "EXPIRED".equals(doc.getPublishStatus())) ? -1 : doc.getStatus());
        DocumentPipelineState st = byDoc.get(doc.getId());
        if (st != null) {
            vo.setTaskId(st.getTaskId());
            vo.setPipelineStatus(st.getStatus());
            vo.setStep(st.getStep());
            vo.setErrorStep(st.getErrorStep());
            vo.setErrorMsg(st.getErrorMsg());
            vo.setRetryCount(st.getRetryCount());
        }
        return vo;
    }).toList();
}
```

- **坑**：`Collectors.toMap` 必须给合并函数，否则重复 document_id 直接抛 `IllegalStateException`；`createTime` 可能为 null（测试 mock 未 set），合并函数要判空。
- 需要的 import：`QueryWrapper`、`Collectors`、`Function`、`Collections`、`Map`（`LocalDateTime`、`List` 已在文件中）。
- 重跑 Task 1 → 绿。

### Task 3 — 红：3 处构造补齐 + `syncDocState` 对称断言

- 改 3 处 `new PipelineStepExecutorTemplate(...)` 各加一个 `documentMapper` 参数。**位置固定为 `stateMapper` 之后**（与 Task 4 构造器签名一致，避免三处错位）。构造器现为 10 参（`PipelineStepExecutorTemplate.java:54-74`），加完变 11 参：
  - `PipelineStepExecutorTemplateTest.java:82-83`
  - `ResumeVectorizeTest.java:81-84`
  - `DocumentPublishApprovalPipelineIT.java:218-221`
  - 前两处需要在测试类里新增 `@Mock DocumentMapper documentMapper`（若尚无）；IT 里需要真实/模拟 DocumentMapper（看该文件现有 mapper 获取方式，优先复用，不新起 DB 连接）。
- 在 `PipelineStepExecutorTemplateTest` 追加 2 条用例：
  - `failShouldWriteDocStatusMinusOneAndErrorMessage`：mock `documentMapper.update(any(), any(UpdateWrapper.class))`（**第一参是 `null`，必须用无类型 `any()`；写成 `any(Document.class)` 在 Mockito 2+ 不匹配 null**）；触发一次步骤异常走 `fail()`；用 `ArgumentCaptor<UpdateWrapper>` 断言 set 了 `status=-1`、`error_msg` 非空、`update_time` 非空，且**不含** `publish_status`。
  - `successShouldClearDocErrorMsg`：走一次成功路径；用 `ArgumentCaptor` 分别捕获 `documentMapper.update` 的调用（成功路径只有一次 `syncDocState(..., 2, null)`），断言该 wrapper 里 `status=2`、`error_msg` 被显式 set 为 null（`UpdateWrapper` 的 `set("error_msg", null)` 是唯一能写 null 的写法）。**注意：`fail()` 与 `success()` 各调一次 `update`，是两次独立调用，不要写成"同一 wrapper"。**
- 跑 `mvn -o -q -pl company-rag-document test -Dtest=PipelineStepExecutorTemplateTest` → 编译失败（构造器参数不匹配）= 红。

### Task 4 — 绿：构造器 + `syncDocState` + fail/success 调用

- `PipelineStepExecutorTemplate` 加字段 `private final DocumentMapper documentMapper;`，构造器在 `stateMapper` 之后加参数 `DocumentMapper documentMapper` 并赋值（`this.documentMapper = documentMapper;`）。签名变为 11 参，与 Task 3 三处调用一致。
- 新增私有方法（**字符串列名，与 `clearErrors` 同型**）：

```java
private void syncDocState(Long docId, Long tenantId, int status, String errorMsg) {
    try {
        documentMapper.update(null, new UpdateWrapper<Document>()
                .eq("id", docId)
                .eq("tenant_id", tenantId)
                .set("status", status)
                .set("error_msg", errorMsg)          // null 也会被显式写入
                .set("update_time", LocalDateTime.now()));
    } catch (Exception ex) {
        log.warn("同步 doc 状态失败（不影响管道主流程） | documentId={} tenantId={} status={}",
                docId, tenantId, status, ex);
    }
}
```

- `fail():318-329` 在 `stateMapper.updateById(s)` 之后加 `syncDocState(task.getDocumentId(), task.getTenantId(), -1, s.getErrorMsg())`（`s` 是该方法内的 `DocumentPipelineState`，`getErrorMsg()` 已在 `:326` 赋值）。
- `success():287-300` 在 `stateMapper.update(null, clearErrors(taskId))` 之后加 `syncDocState(task.getDocumentId(), task.getTenantId(), 2, null)`。
- **坑**：`update(null, wrapper)` 的第一参数为 null（只靠 wrapper set），不能传 `new Document()`——后者会触发 MP 默认 NOT_NULL 策略，可能把 `publish_status` 覆写成 null（该列 `updateStrategy=NEVER` 只是封死 `updateById`，wrapper 显式 set 才安全）。
- 重跑 Task 3 → 绿；同时跑 `ResumeVectorizeTest` / `DocumentPublishApprovalPipelineIT` 确认构造变更无回归。

### Task 5 — 红：`DocumentControllerStatusTest`（新增）

新建 `company-rag-web/src/test/java/com/company/rag/web/controller/DocumentControllerStatusTest.java`，仿 `DocumentControllerUnpublishTest.java:27-41` 的 `@ExtendWith(MockitoExtension.class)` + `@Mock` + `@InjectMocks` 直调。

- **`@BeforeEach` 统一 `TenantContext.setTenantId(7L)`**：`UnpublishTest:36-39` 的 `@AfterEach` 会清成 null，而 `requireTenantId():114-119` 缺租户直接抛 `IllegalArgumentException`。用例 3/4/5 若各自不设租户会红在断言之前。用例 2 显式 `TenantContext.setTenantId(null)` 覆盖。
- **`@AfterEach` 同时清 `TenantContext` 与 `SecurityContextHolder.clearContext()`**（塞了认证的用例不能污染后续用例）。

用例：

1. `listShouldDelegateToPipelineServiceWithTenant`：mock `listStatuses(7L)` 返回 1 条带长 `errorMsg` 的 VO；断言 `result.getCode() == 200` 且委托发生。
2. `listShouldRejectWhenTenantMissing`：`TenantContext.setTenantId(null)` → 断言 `IllegalArgumentException`，`verify(listStatuses, never())`。
3. `viewerShouldNotReceiveErrorMsgFromList`（#2）：塞 VIEWER 认证（`new UsernamePasswordAuthenticationToken("v", "pw", List.of(new SimpleGrantedAuthority("ROLE_VIEWER")))`）；断言返回 VO 的 `errorMsg == null`、`errorStep` 保留。
4. `viewerShouldNotReceiveErrorMsgFromStatus`（#2，关键）：同样 VIEWER，调 `controller.status(taskId)`；断言 `PipelineStatusVO.errorMsg == null`。**这条防止只修 `/list` 漏 `/status`**。
5. `adminShouldReceiveTruncatedErrorMsg`：塞 ADMIN 认证，构造 200 字符 `errorMsg`；断言 `errorMsg.length() === 120` 且以 `…` 结尾（口径见 Task 6，不是 121）。

跑 `mvn -o -q -pl company-rag-web -am test -Dtest=DocumentControllerStatusTest -Dsurefire.failIfNoSpecifiedTests=false` → 编译失败 = 红（`-am` 理由见验证收口）。

### Task 6 — 绿：`list()` 改 VO + `applyErrorMsgPolicy`

`DocumentController`：
- `list():66-70` 改为 `public R<List<DocumentStatusVO>> list()`，调 `documentPipelineService.listStatuses(tenantId)`，随后 `result.forEach(this::applyErrorMsgPolicy)`。
- `status():48-51` 改为先取 `PipelineStatusVO vo = documentPipelineService.getStatus(taskId, tenantId);`，再 `applyErrorMsgPolicy(vo)`（vo 可能为 null，方法内判空），最后 `R.ok(vo)`。
- 新增（**两个重载，不能合并成一个 Object**）：

```java
private boolean isViewer() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getAuthorities().stream()
            .anyMatch(a -> "ROLE_VIEWER".equals(a.getAuthority()));
}
private String truncateError(String s) {
    if (s == null) return null;
    return s.length() <= 120 ? s : s.substring(0, 119) + "…";   // 总长恰好 120，勿写成 substring(0,120)+"…"（121，用例 5 会红）
}
private void applyErrorMsgPolicy(DocumentStatusVO vo) {
    if (vo == null) return;
    vo.setErrorMsg(isViewer() ? null : truncateError(vo.getErrorMsg()));
}
private void applyErrorMsgPolicy(PipelineStatusVO vo) {
    if (vo == null) return;
    vo.setErrorMsg(isViewer() ? null : truncateError(vo.getErrorMsg()));
}
```

- **坑**：`hasRole('VIEWER')` 对应 authority 是 `ROLE_VIEWER`，不要判 `"VIEWER"` 字面量；测试里塞的 authorities 必须带 `ROLE_` 前缀。
- 重跑 Task 5 → 绿。

### Task 7 — 红：前端测试断言（两页）

新增 `frontend-tests/test/document-status-frontend.test.js`：
- `import { loadPureFunctions, extractPureBlock, extractInlineScripts, INDEX_HTML_PATH, DOCUMENTS_HTML_PATH, DOC_STATUS_EXPORTED } from '../src/pure-module.js'`。
- 用 `DOC_STATUS_EXPORTED` 对两页源码各 `loadPureFunctions(readFileSync(INDEX_HTML_PATH, 'utf8'), DOC_STATUS_EXPORTED)` 与 `loadPureFunctions(readFileSync(DOCUMENTS_HTML_PATH, 'utf8'), DOC_STATUS_EXPORTED)` 一次，断言两页都导出同组函数。
- 用例（对两页各跑一遍，用 `for (const path of [INDEX_HTML_PATH, DOCUMENTS_HTML_PATH])`）：
  1. `combineStatus({publishStatus:'REJECTED', pipelineStatus:'PENDING_APPROVAL'})` → `text='已拒绝'`、`poll=false`、`terminal=true`（S1 优先级）。
  2. `EXPIRED` 同上。
  3. `combineStatus({pipelineStatus:null, taskId:null})` → `text` 含"历史记录"、`poll=false`、`retry=false`（S4）。
  4. 八态表逐一断言文案与 `poll/terminal`：仅 `SUCCESS/FAILED` 为 terminal；`PENDING_APPROVAL` 的 `poll=false`；其余非终态 `poll=true`（**构造时一律带 `taskId:'x'`，否则 `poll` 因 `!!vo.taskId` 为 false**）。
  5. `canRetry({pipelineStatus:'FAILED', taskId:'x'}, 'viewer') === false`；`'admin' === true`；`'VIEWER' === false`（大小写，W6）；`taskId=null` → false。
  6. `DOC_POLL_MAX_ATTEMPTS === 100`。
  7. **语法守卫**：`extractInlineScripts(readFileSync(path, 'utf8'))` 每段 `new vm.Script(code)` 不抛（两页都要），并断言 `scripts.length > 0`。**注意 `extractInlineScripts` 的参数是 HTML 文本不是路径（`pure-module.js:52`）——传 path 会返回空数组让守卫静默空跑。**
  8. **参数生效守卫（防 F3 假绿）**：断言 `loadPureFunctions(indexHtml, DOC_STATUS_EXPORTED).DOC_STATUS_PAGE_TAG === 'index'` 且 `loadPureFunctions(documentsHtml, DOC_STATUS_EXPORTED).DOC_STATUS_PAGE_TAG === 'documents'`。若 `loadPureFunctions` 内部仍写死 `extractPureBlock()`，两页都会返回 `'index'` → 立即红。另断言 `extractPureBlock(indexHtml) !== extractPureBlock(documentsHtml)`。
  9. **`/status` 适配断言（防 F1）**：`adaptStatus({status:'PARSING', step:'ParseStep', errorMsg:null}, 'task-1')` → `pipelineStatus==='PARSING'`、`taskId==='task-1'`、`status===undefined`（不得混入 ETL 粗粒度）；再 `combineStatus(...)` → `text==='解析中'`、`poll===true`；`adaptStatus({status:'FAILED', errorStep:'VECTORIZE'}, 't2')` → `combineStatus(...).retry === true`；`adaptStatus(null, 't3')` → `combineStatus(...).text` 含"历史记录"。
- 跑 `cd frontend-tests && node --test` → 导入 `DOCUMENTS_HTML_PATH` 失败 = 红。

### Task 8 — 绿：加载器参数化 + 两页锚点纯函数

- `frontend-tests/src/pure-module.js`：
  - 加 `DOCUMENTS_HTML_PATH = join(HERE, '..', '..', 'company-rag-web', 'src', 'main', 'resources', 'templates', 'documents.html')`。
  - `export const DOC_STATUS_EXPORTED = ['DOC_STATUS_PAGE_TAG','DOC_POLL_MAX_ATTEMPTS','adaptStatus','combineStatus','isTerminal','statusText','statusTagType','canRetry'];`
  - 改 `loadPureFunctions(html = readFileSync(INDEX_HTML_PATH, 'utf8'), exportedNames = EXPORTED)`，**函数体三处都要改**：`const block = extractPureBlock(html);`（**必须把 html 传进去，否则 Task 7 用例 8 会红、双页断言全是假绿**）、`return {${exportedNames.join(', ')}}`、遍历 `exportedNames`；错误信息改为通用"未导出 X"（不再硬编码 index.html）。
  - **同步把 `extractPureBlock` 的错误信息里的 "index.html" 改为通用措辞**（`:33/:36/:39/:43`）——documents.html 锚点异常时会误报文件名。
  - 现有 `approval-frontend.test.js:19` 的 `loadPureFunctions()` 与 `:25` 的 `extractInlineScripts()` 调用无需改（默认参数兼容）。
- `index.html`：在既有 `FRONTEND-PURE-START/END` 锚点块内（`:1201-1262`）**追加**以下纯函数（不新起锚点，复用同一块）：

```js
const DOC_STATUS_PAGE_TAG = 'index';   // documents.html 里为 'documents'，仅此值不同
const DOC_POLL_MAX_ATTEMPTS = 100;
// /status 返回 PipelineStatusVO（字段名 status），/list 返回 DocumentStatusVO（字段名 pipelineStatus）。
// 统一在轮询路径转成标准形状；绝不把 Document.status（0/1/2/-1）当管道态。
function adaptStatus(res, taskId) {
    if (!res) return { pipelineStatus: null, taskId: taskId, step: null,
                       errorStep: null, errorMsg: null, retryCount: 0, publishStatus: null };
    return {
        pipelineStatus: res.pipelineStatus || res.status || null,
        taskId: taskId,
        step: res.step || null,
        errorStep: res.errorStep || null,
        errorMsg: res.errorMsg || null,
        retryCount: res.retryCount || 0,
        publishStatus: res.publishStatus || null
    };
}
function combineStatus(vo) {
    if (!vo) return { text: '历史记录（状态未知）', tag: 'info', terminal: true, poll: false, retry: false };
    if (vo.publishStatus === 'REJECTED') return { text: '已拒绝', tag: 'danger', terminal: true, poll: false, retry: false };
    if (vo.publishStatus === 'EXPIRED') return { text: '已过期', tag: 'warning', terminal: true, poll: false, retry: false };
    if (!vo.pipelineStatus) return { text: '历史记录（状态未知）', tag: 'info', terminal: true, poll: false, retry: false };
    const M = { PENDING:'排队中', PARSING:'解析中', CHUNKING:'切分中', RAG_INGEST:'入库中',
                PENDING_APPROVAL:'待审批', VECTORIZING:'向量化中', SUCCESS:'已完成', FAILED:'失败' };
    const terminal = vo.pipelineStatus === 'SUCCESS' || vo.pipelineStatus === 'FAILED';
    return {
        text: M[vo.pipelineStatus] || vo.pipelineStatus,
        tag: terminal ? (vo.pipelineStatus === 'SUCCESS' ? 'success' : 'danger') : 'warning',
        terminal,
        poll: !terminal && vo.pipelineStatus !== 'PENDING_APPROVAL' && !!vo.taskId,
        retry: vo.pipelineStatus === 'FAILED' && !!vo.taskId
    };
}
function isTerminal(vo) { return combineStatus(vo).terminal; }
function statusText(vo) { return combineStatus(vo).text; }
function statusTagType(vo) { return combineStatus(vo).tag; }
function canRetry(vo, role) {
    const r = role && typeof role === 'object' && 'value' in role ? role.value : role;
    return String(r || '').toLowerCase() !== 'viewer' && combineStatus(vo).retry;
}
```

- `documents.html`：新建 `FRONTEND-PURE-START/END` 锚点块，**只放上面这一组函数**（不复制既有 6 个审批流式函数——那正是第二轮 #5 指出的退化），且 `DOC_STATUS_PAGE_TAG = 'documents'`。位置建议 `:100` 附近（`publishStatusTagType` 之后，仍在 `setup()` 内）。
- **坑**：除 `DOC_STATUS_PAGE_TAG` 的值外，两页函数体必须逐字一致（测试对两页跑同一组断言）；`DOC_POLL_MAX_ATTEMPTS` 必须在锚点块内，否则测试抽不到。
- 跑 `cd frontend-tests && node --test` → 纯函数断言绿；模板接线尚未做，Task 9 继续。

### Task 9 — 前端模板与轮询（两页）

**共用的轮询语义（两页各自实现一份，不抽 `static/`）**：

- **请求后先适配**：`const vo = adaptStatus(json && json.data, taskId)`，再 `combineStatus(vo)`。**禁止把 `/status` 的原始响应直接交给 `combineStatus`/`statusText`/`isTerminal`**（F1：`PipelineStatusVO.status` ≠ `pipelineStatus`，会显示"历史记录"且 `terminal=true` 导致第一次 tick 就停表）。
- **移出条件**：`terminal === true`（SUCCESS/FAILED）**或 `poll === false`**（PENDING_APPROVAL 挂起、null 响应）都移出轮询集；集合空即 `clearInterval`。挂起项显示"待审批"，靠 `visibilitychange` 重拉 `/api/document/list` 恢复（spec §4 第 5 步），**不能**让它一直轮询到 100 次后误报"状态长时间未更新"。
- **计数按 taskId 独立**：`attemptCounts = new Map<taskId, number>`，每个 taskId 单独累加到 `DOC_POLL_MAX_ATTEMPTS`；不要用全局单计数器（多文件并发会互相消耗，spec §4 第 6 步、§9 要求"单任务上限"）。超限移出并提示"状态长时间未更新，可刷新查看"。
- **`/status` 返回 `data:null` 按 spec §4.2 区分**：该 taskId 已从最新列表 VO 中消失 → 正常删除，静默移出不报错；文档仍在列表却返回 null → 静默停表 + `console.warn`。跨租户 taskId 走第一分支，不误报。
- **`apiRequest` 401 时返回 `null` 而非抛异常**（`index.html:713`），轮询里必须先判 `json == null` 再取 `.data`，避免 `TypeError`；此时停表即可（`apiRequest` 已给提示并跳转）。
- **批次生命周期（spec §4.1）**：以 `on-change` 的 `fileList` 为真值源维护 `uid → taskId`；`on-error` 的文件标"上传失败"、不计入轮询；**全部文件到终态（上传失败 / SUCCESS / FAILED / 轮询超限）才允许自动关闭弹窗**，未到终态时关闭需二次确认，关闭后轮询由列表页承接；失败文件计入终态。
- **PUBLISHING 说明文案（W7）**：失败行且 `publishStatus === 'PUBLISHING'` 时附文案"该文档发布态为生效中，暂不能删除；请重跑或联系管理员"（后端 409 不改）。

**index.html**：
- `:457-459` 状态标签改为 `:type="statusTagType(doc)"` / `{{ statusText(doc) }}`；旁边加失败详情 `el-tooltip`（`content` 取 `doc.errorStep + '：' + (doc.errorMsg || '')`，`errorMsg` 为 null 时只显示 `errorStep`；窄栏用 tooltip 不塞正文，W6）。
- `:460` 旁追加紧凑重跑按钮：`v-if="canRetry(doc, role)"` → `retryTask(doc)`。
- `:1474-1482` `onUploadSuccess`：**签名改为 `(res, uploadFile)`**——el-upload 的 `on-success` 回调是 `(response, uploadFile, uploadFiles)`，当前只收 `res`，拿文件名必须从 `uploadFile.name` 取。保存 `res.data`（taskId）与 `uploadFile.name` 到 `activeTasks`（`Map<uid, {taskId,fileName}>`，uid 取 `uploadFile.uid`）；**不立即关弹窗**，弹窗切到步骤条视图；`loadDocuments()` 保留。
- 新增轮询：`activeTasks`、`pollTimer`、`attemptCounts`、`startPolling/stopPolling/tickPoll`；每 3s 并发 `GET /api/document/status/{taskId}`（**只用 `apiRequest`**——它已自动加 `X-Tenant-Id` + `Authorization`，见 `index.html:696-706` 且返回已解析的 json；**index.html 里没有 `authHeaders` 函数，那个只在 documents.html:109，照抄会 ReferenceError**）；`visibilitychange` 重检；`onUnmounted`（`:1799`）停表。
- `loadDocuments():764-769` 拿 VO 后把满足 `combineStatus(doc).poll` 的 taskId 加入轮询集。
- `retryTask(doc)` → `POST /api/document/{taskId}/retry-step`；失败回显 `msg`；成功后重新入轮询集（不强制打开上传弹窗，spec §4 第 7 步）。
- `return {...}`（`:1804-1810`）补齐新增的模板绑定名。
- 模板 `:536-553` 上传弹窗加步骤条区（`v-if="activeTasks.size"`），逐行文件名 + `statusText(适配后对象)` + `errorStep/errorMsg` tooltip。

**documents.html**：
- `:39-40` 状态列同步 `statusText/statusTagType`；`:51-63` 操作列加 `v-if="canRetry(scope.row, role)"` 的重跑按钮。**必须新增 `const role = ref(localStorage.getItem('role') || 'user')`**（仿 `isAdmin:77` 的 localStorage 读法），并在 `return {...}` 中导出——该文件目前只有 `isAdmin`，没有 `role`，直接绑 `role` 会是 undefined。
- **轮询一律用 `fetch(url, { headers: authHeaders() })` + `await res.json()`**（`:109-119` 的既有写法）。**documents.html 没有 `apiRequest`**，不能照抄 index.html 的封装；否则 ReferenceError。401 由该页自行判 `res.status` 后静默停表。
- `loadDocs():115-119` 后补齐轮询集（与 index 同语义，函数副本写在本地）。
- 在 `return {...}`（`:180`）补齐绑定名。
- **坑**：两页轮询逻辑重复是已接受代价（spec §6.2 用双锚点测试防漂移），不要抽 `static/` 共享文件。
- 跑 `cd frontend-tests && node --test` 全绿（含语法守卫）。再 `mvn -o -q -pl company-rag-web resources:resources` 同步模板。

### Task 10 — 文档同步 + 验证收口

- `Document.java:23` 注释 `3-失败` → `-1-失败`。
- `.gientech/harness/api-contracts.md:73-78`：改"响应"为 `R<List<DocumentStatusVO>>`，备注写明新增字段、不含 `filePath`、VIEWER 的 `errorMsg=null`；**顺带订正 `:76-77` 的 `page`/`size` 参数与 `R<Page<DocumentInfo>>` 失真**（接口实际无分页，W7）。
- 按 spec §6.3 的 11 条手工清单做浏览器/接口实测（重点：新租户空列表不 500、VIEWER 两端点无 errorMsg、审批拒绝显示"已拒绝"、多文件批次、`/status` 返回 null 时静默、PENDING_APPROVAL 不误报超时）。
- `git add` + commit（**不 push**，用户未要求）。

---

## 验证收口

| 层 | 命令 | 绿的标准 |
|---|---|---|
| document 模块 | `mvn -o -q -pl company-rag-document test -Dtest=DocumentStatusListTest,PipelineStepExecutorTemplateTest,ResumeVectorizeTest` | 7 用例 + 对称性断言全绿，IT 构造编译通过。**无需 `-am`**：document 依赖的 common/tenant artifact 已在真实仓库，本轮未改其 API，实测该命令可跑通 |
| web 模块 | `mvn -o -q -pl company-rag-web -am test -Dtest=DocumentControllerStatusTest,DocumentControllerUnpublishTest -Dsurefire.failIfNoSpecifiedTests=false` | 5 用例全绿，既有下架测试无回归。**必须 `-am`**：真实 localRepository 由 `settings.xml:10` 指向 `D:/programFile/ai-repository`，其中有 2026-11-30 安装的 `company-rag-document-1.0.0-SNAPSHOT.jar`，**不含本轮新增的 `listStatuses`/`DocumentStatusVO`**；不加 `-am` 会用旧 jar 编译 web 模块 → 找不到符号。`-Dsurefire.failIfNoSpecifiedTests=false` 防止 `-am` 连带的上游模块因无匹配测试类而报错 |
| 前端 | `cd frontend-tests && node --test` | 既有审批断言 + 新增两页状态断言 + 参数生效守卫 + `/status` 适配断言 + 两页语法守卫全绿 |
| 模板同步 | `mvn -o -q -pl company-rag-web resources:resources` | 无编译/资源错误 |
| 手工 | spec §6.3 清单 1–11 | 逐条打勾 |

## 风险点

1. **构造器涟漪**：`PipelineStepExecutorTemplate` 10→11 参数（`:54-74` 实测 10 个），3 处显式构造必须同步，否则 `company-rag-document` 测试编译不过（Task 3 用编译红锁定）。
2. **MP 空集合**：Task 1 用例 2 的 `never()` 校验是硬闸——漏守卫则新租户首登 `/list` 500（`IN ()` 在 PostgreSQL 语法错误）。
3. **lambda 缓存**：装配查询若手滑改成 `LambdaQueryWrapper`，纯 Mockito 单测可能抛 `can not find lambda cache`；坚持字符串列名。
4. **脱敏漏端点**：用例 4 专门锁 `/status`；只改 `/list` 等于没修（viewer 可换端点拿原文）。
5. **viewer 权限判据**：Spring Security 的 `hasRole('VIEWER')` 对应 authority `ROLE_VIEWER`；测试塞错前缀会假绿。
6. **重复 state 装配**：`toMap` 无合并函数会抛异常；`createTime` 为 null 需判空（Task 2 已给骨架）。
7. **前端双份漂移**：两页函数必须逐字一致（除 `DOC_STATUS_PAGE_TAG`）；测试对两页跑同一组断言 + 语法守卫 + 参数生效守卫（`pure-module.js` 参数化后不再强制 documents.html 复制审批函数）。
8. **删除死锁体验**：改造后失败文档显示"失败"但 PUBLISHING 仍 409 删不掉，UI 必须给说明文案（spec §8 已登记，本 spec 不改后端）。
9. **`update_time` 全局通病**：本次只在 `syncDocState` 补，其他写入路径仍不刷新；不要写成"修复了 update_time"。
10. **前端认证头函数会错抄**：index.html 没有 `authHeaders`（只有 `getAuthHeaders`/`apiRequest`），`authHeaders` 只在 documents.html；两页按各自封装写，互不可抄。
11. **语法守卫参数类型**：`extractInlineScripts` 收 HTML 文本不是路径，传 path 会返回空数组导致守卫假绿；必须 `readFileSync(path,'utf8')` 且断言非空。
12. **上传回调签名**：`onUploadSuccess` 现行只收 `res`，取文件名／uid 必须改签名为 `(res, uploadFile)`，否则步骤条文件名 undefined。
13. **`canRetry` 的 role 解包**：Vue 模板里 `role` 是 ref 会自动解包，但纯函数被直接调用时拿到的是 ref 对象，需 `typeof role === 'object' && 'value' in role` 兜底；且必须 `.toLowerCase()`，否则 `VIEWER` 大写会显示本不该有的重跑按钮。
14. **`/status` 字段不兼容（致命）**：`PipelineStatusVO.java:10` 是 `status`，`DocumentStatusVO` 是 `pipelineStatus`。直接把轮询响应交给 `combineStatus` 会全部落进"历史记录"分支且 `terminal=true`，第一次 tick 就停表。**只能用 `adaptStatus` 转换**；更不能在 `combineStatus` 里写 `vo.pipelineStatus || vo.status`——`Document.status` 是 0/1/2/-1，会被当管道态原样渲染。
15. **截断长度 120 vs 121（致命）**：`substring(0,120) + '…'` 是 121 字符，与 spec "截断 120 字符" 及用例 5 的 `≤120` 冲突；统一 `substring(0,119) + '…'`。
16. **`loadPureFunctions` 参数化必须传到内部（致命假绿）**：当前 `pure-module.js:66` 是 `extractPureBlock()`；只改导出名数组而漏改这一行，两页断言实际都读 index.html，W4 修复退化。Task 7 用例 8 的 `DOC_STATUS_PAGE_TAG` 差异断言专门锁这一点。
17. **`PENDING_APPROVAL` 挂起不得退化成超限（致命）**：该态 `terminal=false`，若 tick 只按终态移出，审批模式会连续轮询 5 分钟后误报"状态长时间未更新"。移出条件必须是 `terminal || !poll`，并靠 `visibilitychange` 重拉列表。
18. **列表排序回归**：`DocumentParseServiceImpl.java:161` 有 `orderByDesc("create_time")`；`listStatuses` 必须带上，否则列表顺序不确定（无 ORDER BY）。Task 1 用例 7 锁定。
19. **测试前置租户**：`DocumentControllerUnpublishTest:36-39` 的 `@AfterEach` 会清 TenantContext，新增测试的用例 3/4/5 若不设租户会先抛 `IllegalArgumentException`；统一 `@BeforeEach` 设 7L。
20. **documents.html 无 `apiRequest`**：该页只有 `fetch + authHeaders()`；轮询照抄 index 会 ReferenceError。`apiRequest` 401 返回 `null`（`index.html:713`），轮询取值前必须判空。
21. **spec §4.1/§4.2 的行为必须在 Task 9 落地**：批次关闭条件、失败文件计入终态、`/status` 返回 null 的两种语义、PUBLISHING 说明文案——spec 有、旧计划无；手工清单 §6.3 却要实测，不落地会对不上验收。
22. **tooltip 拿不到"全文"**：spec §3.2/§5 写"截断 120 字符 + tooltip 全文"，但后端已截断，前端无全文可取。本 spec 口径为"tooltip 展示后端下发的摘要"，若要真全文需另开端点（不在范围内）。

> 以上 10–13 为第二轮自审追加；14–22 为第三轮自审（2026-12-01 11:05）追加，均已写入对应 Task。
