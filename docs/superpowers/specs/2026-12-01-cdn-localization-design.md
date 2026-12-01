# 前端第三方资源本地化（内网离线可用）— 设计文档 v3

日期：2026-12-01
状态：v3（第三轮复核后修订，待用户复核 → writing-plans）
修订：v1 → v2 处理 2 项严重 + 6 项警告（§八）；v2 → v3 处理 1 项严重 + 6 项警告 + 3 项提示（§九）
范围：`company-rag-web` 的 8 个页面模板 + `static/vendor/` 4 个资源文件 + `SecurityConfig` / `WebMvcConfig` 各 1 处放行 + `.gitattributes` 1 条 + `frontend-tests` 1 个新测试 + `SecurityConfigPageWhitelistTest` 1 处新增断言 + `VendorAssetsTest` 新建

> **本设计只把外网资源搬到应用内，不改任何业务行为、不升级任何第三方版本。** 判据：实施前后每个页面调用的函数、组件用法、页面结构逐字不变，唯一差异是 `<script src>` / `<link href>` 从 `https://cdn.staticfile.net/...` / `https://unpkg.com/...` 变为 `/vendor/...`，且 `login.html` 的版本从不固定的 `vue@3` / `element-plus/dist` 固定为 3.4.21 / 2.6.1（与其余 7 页一致）。

---

## 一、问题：内网/离线部署整站白屏

### 1.1 实地核查（2026-12-01）

`company-rag-web/src/main/resources/templates/` 共 9 个模板，其中 8 个从外网加载前端框架：

| 页面 | 外链数 | 来源 | 资源 |
|---|---|---|---|
| `index.html` | 4 | staticfile | Vue 3.4.21 + Element Plus 2.6.1（JS/CSS）+ Icons 2.3.1 |
| `admin.html` | 4 | staticfile | 同上 |
| `documents.html` | 4 | staticfile | 同上 |
| `eval.html` | 4 | staticfile | 同上 |
| `workflow-definitions.html` | 4 | staticfile | 同上 |
| `approval-center.html` | 3 | staticfile | Vue + Element Plus JS/CSS（无 Icons） |
| `audit-log.html` | 3 | staticfile | Vue + Element Plus JS/CSS（无 Icons） |
| `login.html` | 3 | **unpkg，无版本号** | `vue@3` + `element-plus/dist`（JS/CSS） |
| `mcp-status.html` | 0 | — | 纯 HTML，无框架（唯一不受影响的页面） |

- `static/` 目录文件数 = **0**，无任何本地兜底。
- `login.html:7,34,35` 用 `https://unpkg.com/vue@3/dist/vue.global.prod.js` 等非固定版本地址，与其他 7 页口径不一致，存在版本漂移风险。

**后果**：内网/离线环境下 `Vue` 与 `ElementPlus` 不存在，8 个页面的 `const { createApp } = Vue`（如 `admin.html:55`、`index.html:640`）与 `.use(ElementPlus)` 在加载阶段抛 `ReferenceError`，整站白屏，包括登录页——用户连修复入口都没有。这是部署即致命的可用性问题，不是体验优化。

**补充（v3 第三轮复核）**：全模板 grep `ElementPlusIconsVue` **零引用**；`<el-icon>` 仅见于 `index.html:93`（CSS 选择器）与 `:549`（emoji 内容），均不依赖 Icons 包。故 Icons 缺失本身不抛错，5 个页面加载它属现状冗余。本次按 §0 判据"仅换 `src`/`href`、逐字等价"照常本地化，不删 script 标签，也不把它误列为白屏根因。

### 1.2 关键约束：本地资源默认会被 401 拦截

这是本设计最容易被忽略、且会直接导致白屏持续存在的点：

- `SecurityConfig.java:121-126` 只 `permitAll` 了 `/static/**`、`/public/**`、`/assets/**`、`/*.js`、`/*.css`、`/*.ico`，其余落入 `anyRequest().authenticated()`（`:163`；`:160` 是 `/api/download/**` 放行，不是兜底规则）。
- `application.yml:26-27` **显式**配置 `spring.web.resources.static-locations: classpath:/static/,classpath:/public/,classpath:/resources/,classpath:/META-INF/resources/`（顺序与 Spring Boot 默认 `META-INF/resources, resources, static, public` 不同，`static/` 排第一）；`application.yml:19-21` 在 `spring.mvc` 节点下注释**不能**设置 `spring.mvc.static-path-pattern`（会破坏 Swagger UI）——注意属性名不是 `spring.web.resources.static-path-pattern`（该属性不存在）。静态资源 URL 前缀保持默认 `/**`，故 `classpath:/static/vendor/x.js` 对应 `/vendor/x.js`。
- 因此 URL `/vendor/xxx.js` **不匹配** `/*.js`（AntPath `/*.js` 只匹配根级单段），落入认证要求 → 未登录时 401 → 登录页仍然白屏。

**结论**：改 `src`/`href` 只是完成一半，必须同步给 `/vendor/**` 开匿名放行，否则本地化后离线表现没有任何改善。

### 1.3 部署链已核实无障碍

- `.dockerignore` 不排除 `static/`，`Dockerfile` 的 `mvn clean package` 会把 `classpath:/static/` 打进 jar，随镜像分发。
- `company-rag-web/pom.xml:45` 有 `spring-boot-starter-thymeleaf`，但仅 `mcp-status.html` 使用 `xmlns:th`；其余 8 页是纯静态模板，本次只换 `src`/`href`，不引入 Thymeleaf 片段。
- 4 个源 URL 在 2026-12-01 实测均返回 HTTP 200（构建前一次性下载可行）。

---

## 二、方案选择

### 2.1 三种候选

| 方案 | 做法 | 判定 |
|---|---|---|
| A | 4 个 vendor 文件提交到 `static/vendor/`；8 页逐个改 `src`/`href`；`SecurityConfig` 加 `/vendor/**` permitAll；三层守卫 | **采纳** |
| B | Thymeleaf `th:replace` 抽取公共 head 片段 | 否 |
| C | Nginx 反代 / 内网 CDN 域名映射 | 否 |

**否决 B**：项目虽引入 Thymeleaf starter，但 8 个目标模板均为纯静态、无 `xmlns:th`。为 4 个资源重写 8 页头部结构，会让 `frontend-tests` 的纯文本锚点解析遇到片段占位符，且丧失"直接用浏览器打开模板"的能力；收益（版本集中一处）在本规模下不足以抵消风险。

**否决 C**：模板不改但资源不随 jar 分发，需要额外部署反向代理或域名劫持，与"一次构建、离线可用"的目标相悖。

### 2.2 A 方案的边界

- 只换 8 页的资源引用路径，`login.html` 额外统一版本；页面内联脚本一行不改。
- `vendor/` 文件命名**不带版本号**（如 `element-plus.full.min.js`），版本信息写在本设计 §3.1 和源文件注释中，避免下次升级出现"文件名写着 2.6.1 内容是 2.7.0"。

---

## 三、架构与组件

### 3.1 资源清单（构建前一次性下载并提交）

| 目标文件 | 源 URL | 版本 | 字节数 | SHA256 |
|---|---|---|---|---|
| `static/vendor/vue.global.prod.min.js` | `https://cdn.staticfile.net/vue/3.4.21/vue.global.prod.min.js` | Vue 3.4.21 | 144109 | `173e4a0c8fa4c5af6ae229174a2841f0644f5b2a0c4f4cb5a49de418c15c17e4` |
| `static/vendor/element-plus.full.min.js` | `https://cdn.staticfile.net/element-plus/2.6.1/index.full.min.js` | Element Plus 2.6.1 | 951787 | `3bf23bf41a921fbb0cebfa2861002507a0c605977848dc5e29715a03139a10fb` |
| `static/vendor/element-plus.css` | `https://cdn.staticfile.net/element-plus/2.6.1/index.css` | Element Plus 2.6.1 | 319600 | `39cb8b2fe02b818cc64e24e410faccc9638263c6433e00ae575649435b685eed` |
| `static/vendor/element-plus-icons.global.min.js` | `https://cdn.staticfile.net/element-plus-icons-vue/2.3.1/global.min.js` | Icons 2.3.1 | 217769 | `6c28d4df4693988a29789d7e640315d47b7c86e7d824464c9fdd94a87ce9ee8d` |

**校验方式必须用上表的字节数 + SHA256 基线比对**，不能依赖下面两种方式（2026-12-01 实测均不可行）：

- **不能靠"首行版本标识"**：只有 Element Plus JS（`/*! Element Plus v2.6.1 */`）与 Icons（`/*! Element Plus Icons Vue v2.3.1 */`）带版本头；Vue 首行是 `var Vue=function(e){...}`，CSS 首行是 `@charset "UTF-8";...`，都没有版本标识。
- **不能靠源站 `Content-Length`**：4 个 URL 中只有 `index.css` 的 HEAD 返回 `Content-Length: 319600`，其余 3 个不返回（分块传输），无法作为比对依据。

**行尾与字节一致性**：4 个源文件本身含 CRLF（Vue 4 行、EP JS 72 行、CSS 1 行、Icons 3 行），本机 `core.autocrlf=true` 会在提交时转 LF、Linux 检出时保持 LF，导致字节数与 SHA256 与基线不一致。因此 `.gitattributes` 必须新增：

```
company-rag-web/src/main/resources/static/vendor/** -text
```

将 vendor 目录标记为非文本（不做行尾转换），保证 Windows/Linux/CI/Docker 四处字节完全一致，SHA256 校验才可跨平台执行。

**实施顺序（实测约束，不可省略）**：`.gitattributes` 规则必须在 vendor 文件**首次 `git add` 之前**就写入工作树/已提交。Git 只在文件被重新哈希时应用新属性——临时仓库实验证明：规则先提交时 blob 保留 `0d 0a`，无规则的对照文件被转成 `0a`；若 vendor 曾在无规则时被 `git add`，之后仅补规则再 `git add` 会因 stat 缓存跳过重算，blob 仍是 LF，SHA256 基线静默漂移。此时必须 `git rm --cached -r company-rag-web/src/main/resources/static/vendor && git add ...`（或先 `touch` 全部文件）强制重算，并用 `git cat-file -p :<path> | sha256sum` 校验 index 内 blob 哈希等于 §3.1 基线。

资源内部无外部依赖（已实测）：CSS 的 `url()` 全部是 `data:` URI 或内部 `#id` 引用；JS 中的 `http(s)://` 全部是 XML 命名空间（`w3.org`）与许可证/注释链接（如 `lodash.com/license`、`underscorejs.org/LICENSE`），不产生网络请求。

**下载完成即提交 git**，之后**前端资源**的构建与运行不再依赖外网。注意这不等价于"容器构建全程离线"：`Dockerfile` 的 `mvn dependency:go-offline`、`apt-get update/install`、`pip3 install -i https://pypi…` 仍需外网；本设计只消除页面加载期的外网请求。

### 3.2 模板改动（8 页）

| 页面 | 改动 |
|---|---|
| `index.html:8-12` | 4 处 `src`/`href` 换 `/vendor/*` |
| `admin.html:7,51-53` | 4 处 |
| `documents.html:7,74-76` | 4 处 |
| `eval.html:7,292-294` | 4 处 |
| `workflow-definitions.html:7,109-111` | 4 处 |
| `approval-center.html:7,353-354` | 3 处（无 Icons） |
| `audit-log.html:7-9` | 3 处（无 Icons） |
| `login.html:7,34,35` | 3 处；unpkg 无版本 → 固定版本的本地文件（实施前记录 unpkg 当前解析版本作为差异基线，见 §七.1） |
| `mcp-status.html` | 不改（无外链） |

### 3.3 后端放行（2 处）

- `SecurityConfig.java:121` 附近新增：
  ```java
  auth.requestMatchers(new AntPathRequestMatcher("/vendor/**")).permitAll();
  ```
  必须放在 `anyRequest().authenticated()`（`:163`）之前；位置与其余静态资源放行（`:121-126`）并列。
- `WebMvcConfig.java:26` 的 `excludePathPatterns` 追加 `/vendor/**`。**性质是防御性优化、不是必需项**：`TenantInterceptor.preHandle` 在无认证且无 `X-Tenant-Id` 头时直接 `return true`，不会查库；只有请求异常携带该头时才会 `tenantMapper.selectById`。静态资源无租户语义，排除可避免这条无意义路径。

**已核验不会冲突的三条链路**：

- `JwtAuthenticationFilter` 对无 `Authorization` 的请求直接 `filterChain.doFilter`，不抛异常；HTML 的 `<script src>` 不会携带自定义头，故 `/vendor/**` 放行后能正常通过。
- `McpSecurityFilter` 只拦截 `/mcp` 与 `/mcp/**`（`:54`），不触碰 `/vendor/**`。
- `SpaFallbackController` 的正则 `@GetMapping("/{path:[^\\.]*}")` 只匹配不含点号的单段路径，`/vendor/x.js` 既含点又是两段，不会被 fallback 吞成 `index` 模板（否则缺失资源会返回 HTML 200，报错更难排查）。

### 3.4 明确不做

- 不引入 SRI 哈希：资源自托管、随 jar 发版，SRI 只在每次版本升级时制造维护负担而不增加信任边界。
- 不保留 CDN 回退：`onerror` 回退会让模板继续含外链，与"零外网请求"目标冲突。
- 不升级版本、不抽 Thymeleaf 片段、不加构建期下载插件。

---

## 四、数据流

1. 浏览器请求任意页面路由（如 `/login`）→ `SecurityConfig` 已 permitAll 该路由 → Thymeleaf 返回模板。
2. 浏览器解析模板，请求 `/vendor/vue.global.prod.min.js` 等本地 URL。
3. `SecurityConfig` 的 `/vendor/**` 放行 → `WebMvcConfig` 排除租户拦截 → Spring `ResourceHttpRequestHandler` 从 jar 内 `classpath:/static/vendor/` 读文件返回。
4. `Vue` / `ElementPlus` 全局对象就绪（Icons 包仅在 5 页加载且零引用）→ 页面内联脚本正常执行。
5. 页面加载全流程零 `http(s)://` 外部请求（容器构建期仍需外网，见 §3.1）；同源、同端口，不需要 CORS 配置。

---

## 五、错误处理与回归守卫

### 5.1 失效形态

- 文件漏提交或路径写错 → 浏览器 404 → 框架全局对象缺失 → 白屏。离线环境没有 CDN 兜底，靠下列三层守卫把住，不靠运行时回退。
- 若仅 `/vendor/**` 忘了放行 → 401（不是 404），同样白屏；Java 测试专门锁这一点。

### 5.2 三层守卫

1. **前端静态扫描**（`frontend-tests/test/vendor-localization.test.js`，新增）：
   - 遍历 9 个模板，正则提取 `<script src="...">` / `<link href="...">` 的**属性值**，断言无 `http(s)://`；口径是"**`src`/`href` 属性值**零外链"，不是"文件内零 `http`"。正则须同时匹配单引号与双引号属性，否则未来改成单引号会漏检。
   - 只匹配属性值，避免把 `mcp-status.html:2` 的 `xmlns:th="http://www.thymeleaf.org"` 误报为外链。
   - 断言每个 `/vendor/*` 引用在 `static/vendor/` 下有**精确同名**文件（区分大小写比对，不能直接用 `fs.existsSync`——Windows 文件系统大小写不敏感，开发机绿、Linux 容器 404）。做法：`readdirSync` 得到真实文件名集合，**先剥离引用中的 `?query` 与 `#fragment`**（兼容 §七.3 的 `?v=` 升级），再逐字比对文件名。
   - 断言 4 个必需文件都存在、非空，且 **SHA256 等于 §3.1 基线**（比"非空"强，能同时发现文件截断、CDN 返回错误页、行尾被转换）。**推论**：实施中不得对这 4 个文件做任何字节改动（删注释、加版权头、格式化均不行），否则基线必须整体重算并同步改前端测试与 `VendorAssetsTest` 两处常量。
2. **Java 测试**：
   - `SecurityConfigPageWhitelistTest` 增加 `/vendor/**` 匿名可达断言，沿用其"非 401/403"口径（standalone MockMvc 下无实际静态资源 handler，返回 404 属预期；若误删放行规则则返回 401，用例转红）。
   - 新增 `VendorAssetsTest`：用 `ClassPathResource("static/vendor/...")` 断言 4 个文件存在、`contentLength() > 0` 且 SHA256 与基线一致。**口径说明**：它证明的是"资源已复制进 `target/classes` 并能被 classpath 读到"，不是"已在最终 jar 内"。由于 `company-rag-web/pom.xml` 无 `<resources>` 过滤配置，`target/classes → web 模块 jar` 这一层等价；但**运行时资源位于 `app.jar!/BOOT-INF/lib/company-rag-web-*.jar!/static/vendor/`**（`bootstrap/pom.xml:87-94` 有 `spring-boot-maven-plugin` repackage，web 模块无 boot 插件），嵌套 jar 解析这层本用例覆盖不到，须由 §5.2 第 3 条的打包后 HTTP 冒烟兜住。若将来有人加资源过滤，本用例会先转红。
3. **手工离线清单**（写入 plan 的验证收口），分两层判定，避免把 API 失败混入白屏判据：
   - **资源层（本设计的验收主体）**：外网 DNS 不可达的环境启动应用，逐页打开 9 个页面，Network 面板确认零外部域名请求、4 个 `/vendor/*` 均 200、除 source map 外零 404、无 `ReferenceError`。另对**打包后的 fat jar / 镜像**做一次 HTTP 冒烟：`curl -I localhost:8080/vendor/vue.global.prod.min.js` 返回 200、`Content-Type: application/javascript`、字节数 144109 —— 这条专门覆盖 `VendorAssetsTest` 测不到的 `BOOT-INF/lib` 嵌套解析。
   - **页面层（内网依赖齐备时再验）**：PG/Redis 等内网依赖可用、外部 LLM 不可达的前提下，确认页面框架渲染完成、无 JS 异常；`/api/**` 失败不单独判为本设计回归。清单需覆盖登录流程（含 `show-password` 切换）。
   - **source map**：Element Plus JS 末尾含 `//# sourceMappingURL=index.full.min.js.map`（实测 `ep-js` 尾部），该 `.map` 不随包提供，只有打开 DevTools 时才请求并 404，不影响功能。**保持文件原样、不删除该行注释**：实测删除会使 `ep.js` 从 951787 → 951745 字节、SHA `3bf23bf4…` → `979cc738…`，直接违反 §3.1 基线与上述两层 SHA256 守卫。清单统一写成"除 source map 外零 404"。

---

## 六、测试计划

| 层 | 测试 | 断言 |
|---|---|---|
| 前端 | `vendor-localization.test.js` | 9 页 `src`/`href` 属性值零 `http(s)://`；vendor 引用剥离 query 后精确同名存在；4 文件 SHA256 等于基线 |
| Java | `company-rag-bootstrap/src/test/.../SecurityConfigPageWhitelistTest.java` 新增用例 | `/vendor/**` 匿名请求非 401/403 |
| Java | `company-rag-web/src/test/.../VendorAssetsTest.java`（新建，资源在本模块 classpath） | 4 个 `ClassPathResource` 存在、非空、SHA256 等于基线 |
| 手工 | 断网逐页 + fat jar 冒烟 | 资源层：零外部域名请求、4 个 `/vendor/*` 均 200、除 source map 外零 404；页面层：内网依赖齐备时无 JS 异常 |

验证命令（实测口径见下方「命令前提」，bootstrap 一条 EXIT=0；web 一条在实施前实测 **EXIT=1**，实施完成并带 `-am` 后 EXIT=0）：
- `cd frontend-tests && node --test`
- `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`
- `mvn -o -q -pl company-rag-web test -Dtest=VendorAssetsTest`
- `curl -sI http://localhost:8080/vendor/vue.global.prod.min.js`（打包后 fat jar / 镜像启动状态）

**命令前提**：`-o -pl ...`（无 `-am`）能跑通，是因为本机 `~/.m2/settings.xml:10` 的 `localRepository=D:/programFile/ai-repository` 已 install 全部 11 个 `com/company` SNAPSHOT。但实测只有 bootstrap 一条成立（EXIT=0）；**web 一条在实施前实测 EXIT=1**——m2 中的旧 `company-rag-document` jar 缺 `DocumentStatusVO` 等新增类，`-pl company-rag-web` 单独构建会解析到旧 jar 而编译失败。故 **web 模块一律带 `-am`**：`mvn -o -q -pl <module> -am test -Dtest=...`；此时 `-Dtest=` 会透传给所有上游模块，须同时加 `-Dsurefire.failIfNoSpecifiedTests=false`，否则上游报 "No tests were executed" 使构建失败。干净 CI 无这些 SNAPSHOT 时，任何模块都必须带 `-am`。

---

## 七、风险与登记

1. **login 页版本跨度未知**：unpkg 的 `vue@3` / `element-plus/dist` 无版本号，意味着线上实际加载版本不可控（可能已是 2.8+）。切到 2.6.1 后，登录页用的 `el-form` / `el-input` / `el-button` 属基础组件、跨版本稳定，但**样式变量与 DOM 结构仍可能有细微差异**。实施前应先在浏览器 DevTools 记录 unpkg 当前解析到的实际版本，作为差异评估基线；手工清单必须覆盖登录流程（含 `show-password` 切换）。
2. **Icons 版本与 EP 版本不同**：Icons 2.3.1 ≠ Element Plus 2.6.1，这是现状（**5 页**加载 Icons：`index` / `admin` / `documents` / `eval` / `workflow-definitions`），本次不改；且 9 页零 `ElementPlusIconsVue` 引用，不把它误判为本地化引入的缺陷或白屏根因。
3. **未来升级与缓存失效**：vendor 文件名不带版本号，升级同名文件后浏览器可能继续用旧缓存（Spring 静态资源未配置版本化 URL）。升级时必须三件事同时做：更新文件内容、**重算并更新 §3.1 的字节数与 SHA256 基线及两处测试常量**、把文件名或引用加上版本标识（如 `?v=2.7.0`）。若采用 `?v=` 形式，§5.2 的前端扫描必须先剥离 `?query`/`#fragment` 再做精确同名比对（query 不参与静态资源路径解析，不会被 Spring 当作文件名）。这也是 §3.4 不采用 SRI 的代价之一——完整性靠 SHA256 测试而非浏览器校验。
4. **许可合规**：三个包均为 MIT，但 Vue 与 CSS 文件**不含版权头**（实测首行无版权声明），自托管分发应保留许可与版权声明。建议在 `static/vendor/` 放 `NOTICE.txt`（用 `.txt` 而非 `.md`：`.dockerignore` 有 `*.md` 排除规则，`.md` 不会进镜像）；Element Plus JS/Icons 的 `/*! ... */` 头已含版本，保留原样勿删。NOTICE 覆盖范围不止三个主包：`ep.js` 内实测含 `https://lodash.com/license`、`http://underscorejs.org/LICENSE`、`https://openjsf.org/` 等打包内第三方声明，应一并收录（从各包官方 LICENSE 抄录，不要从压缩产物里拼）。**任何"给文件加版权头"的做法都会改变字节数与 SHA256**，故只放独立 `NOTICE.txt`，不改 4 个资源文件本体。
5. **大小写与跨平台**：开发机 Windows（大小写不敏感）、部署 Linux（敏感）。引用与文件名必须逐字一致，前端测试用精确比对锁死（见 §5.2）。
6. **行尾一致性**：`.gitattributes` 必须将 vendor 目录标记为 `-text`（见 §3.1），否则 `core.autocrlf=true` 会让 SHA256 基线在 Windows 与 Linux 之间漂移，测试出现"本机绿、CI 红"。
7. **`anyRequest().authenticated()` 顺序**：新增放行必须在其之前，否则静默失效；Java 测试锁死。
8. **范围外**：CDN 资源的 HTTP 缓存头、gzip 压缩、HTTP/2 优化等性能项不在本次范围。1.6MB 未压缩资源在内网可接受。
9. **模板注释文案（实施后补充）**：`index.html:7` 原注释「使用国内 CDN 镜像，提高加载速度和稳定性」在本地化后已失实。§0 判据约束的是「页面调用的函数、组件用法、页面结构」，HTML 注释不参与渲染与执行，故允许修正为指向本地 `/vendor/` 的说明。该修正只改注释文本，不改变任何资源引用、脚本加载顺序或 DOM 结构，不影响 §0 判据与 SHA256 基线。

---

## 八、v1 评审意见落点

| # | 级别 | 意见 | 落点 |
|---|---|---|---|
| S1 | 严重 | §3.1 的"首行版本标识 + Content-Length"校验不可执行：Vue/CSS 无版本头，3/4 URL 的 HEAD 不返回 `Content-Length` | §3.1 改为字节数 + SHA256 基线，并写入实测值；说明两种旧方式为何不可行 |
| S2 | 严重 | vendor 文件含 CRLF、`core.autocrlf=true` 会让 SHA256 跨平台漂移 | §3.1 新增 `.gitattributes` 的 `-text` 规则；§七.6 登记 |
| W1 | 警告 | 文件名不带版本 + 无版本化 URL，升级后浏览器可能用旧缓存 | §七.3 扩写为"升级三件事" |
| W2 | 警告 | `VendorAssetsTest` 只能证明 `target/classes` 有文件，不能证明"在 jar 内" | §5.2 改为准确口径（`target/classes → web jar` 层等价，pom 无 `<resources>` 过滤）；嵌套 jar 层另见 §九 P6 |
| W3 | 警告 | 前端扫描只匹配双引号会漏检；Windows 大小写不敏感会让本地绿、Linux 404 | §5.2 要求单双引号都匹配、用 `readdirSync` 精确比对 |
| W4 | 警告 | EP JS 末尾 `sourceMappingURL` 指向不存在的 `.map`，DevTools 会 404 | §5.2 手工清单注明"除 source map 外零 404"；**v3 按 §九 P1 撤销"实施时删除该注释行"的建议**（与 SHA256 基线冲突） |
| W5 | 警告 | Vue/CSS 无版权头，MIT 自托管分发需保留许可声明 | §七.4 新增 `NOTICE.txt`（用 `.txt` 规避 `.dockerignore` 的 `*.md`） |
| W6 | 警告 | login 页 unpkg 无版本号，跨度未知，风险 1 只提"组件行为"未提样式 | §七.1 扩写，要求实施前记录 unpkg 实际解析版本 |
| — | 补充 | `WebMvcConfig` 排除 `/vendor/**` 被写成必需项 | §3.3 改为"防御性优化、非必需"，并补三条已核验不冲突的链路（JWT 过滤器、MCP 过滤器、SPA fallback） |

---

## 九、v2 第三轮复核意见落点（2026-12-01）

复核方式：重新下载 4 个资源核对字节数 / SHA256 / CRLF 行数 / 首行 / HEAD `Content-Length` / `sourceMappingURL` / CSS `url()`；逐页 grep 9 个模板与全部引用源码的行号；实跑 `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`（EXIT=0）；在临时 Git 仓库实验 `-text` 与 stat 缓存行为。**v2 的 S1/S2 实证基线全部复验通过，本轮无一项推翻其结论。**

| # | 级别 | 意见 | 落点 |
|---|---|---|---|
| P1 | 严重 | §5.2 "删除 `sourceMappingURL` 更干净" 与 §3.1 字节数+SHA256 基线、两处 SHA256 守卫互斥（实测 951787→951745、SHA `3bf23bf4…`→`979cc738…`） | §5.2 第 3 条 撤销该可选建议，改为"保持文件原样 + 清单注明除 source map 外零 404"，并写明字节改动后果；§八 W4 落点同步订正 |
| P2 | 警告 | `anyRequest()` 行号写成 `:160`（实为 `:163`）；`spring.web.resources.static-path-pattern` 属性不存在；漏引 `application.yml:27` 显式 `static-locations` | §1.2 逐条订正，结论保持不变 |
| P3 | 警告 | 两条 `mvn -o -pl` 命令隐含"本机已 install SNAPSHOT"前提；补 `-am` 又有 `-Dtest=` 透传问题 | §六 增加命令前提、CI 写法与 `curl` 冒烟命令 |
| P4 | 警告 | `-text` 仅在文件首次 `add` 前生效；先 add 后补规则会因 stat 缓存静默不重算 | §3.1 增加实施顺序、`git rm --cached` 重算步骤与 blob 哈希校验 |
| P5 | 警告 | §七.3 的 `?v=` 升级方案会撞 §5.2 精确同名比对 | §5.2 第 1 条 补剥离 query；§七.3 补重算基线 |
| P6 | 警告 | `VendorAssetsTest` 只覆盖 `target/classes`，未覆盖 fat jar 内 `BOOT-INF/lib` 嵌套解析 | §5.2 第 2 条 口径订正 + §5.2 第 3 条 / §六 增加打包后 HTTP 冒烟 |
| P7 | 警告 | "构建、部署全程不依赖外网" 与 Dockerfile 的 go-offline / apt / pip 冲突 | §3.1 改为"前端资源不再依赖外网"；§四 同步收窄 |
| P8 | 警告 | 手工清单"断网 + 无控制台错误"口径过宽，`/api/**` 失败会污染白屏判据 | §5.2 第 3 条 拆资源层 / 页面层；§六 表格同步 |
| P9 | 提示 | 9 页零 `ElementPlusIconsVue` 引用，Icons 非白屏根因；§七.2 "7 页已如此" 实为 5 页，218KB 属现状冗余 | §1.1 订正因果链、§四 / §七.2 同步订正（按 §0 判据仍照常本地化） |
| P10 | 提示 | "9 页零外链" 与 `mcp-status.html:2` 的 `xmlns:th` 措辞冲突 | §5.2 第 1 条、§六 限定为 "`src`/`href` 属性值" |
| P11 | 提示 | `ep.js` 内含 lodash / underscore 等打包内第三方许可声明；加版权头会破坏 SHA 基线 | §七.4 扩写 NOTICE 范围并禁止改资源文件本体 |
| — | 补充 | 通读 v3 全文另发现 3 处 v2 遗留的内部不一致：§3.3 静态资源放行行号写成 `:121-125`、§3.3 "两条链路" 实为三条、§四 仍把 Icons 列为必需全局对象 | §3.3、§四 同步订正 |
