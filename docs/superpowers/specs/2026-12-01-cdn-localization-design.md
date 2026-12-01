# 前端第三方资源本地化（内网离线可用）— 设计文档 v1

日期：2026-12-01
状态：v1（待用户复核）
范围：`company-rag-web` 的 8 个页面模板 + `static/vendor/` 4 个资源文件 + `SecurityConfig` / `WebMvcConfig` 各 1 处放行 + `frontend-tests` 1 个新测试 + `SecurityConfigPageWhitelistTest` 1 处新增断言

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

**后果**：内网/离线环境下 `Vue`、`ElementPlus`、`ElementPlusIconsVue` 三个全局对象不存在，所有页面的 `createApp(...)` 在加载阶段抛 `ReferenceError`，整站白屏，包括登录页——用户连修复入口都没有。这是部署即致命的可用性问题，不是体验优化。

### 1.2 关键约束：本地资源默认会被 401 拦截

这是本设计最容易被忽略、且会直接导致白屏持续存在的点：

- `SecurityConfig.java:121-125` 只 `permitAll` 了 `/static/**`、`/public/**`、`/assets/**`、`/*.js`、`/*.css`、`/*.ico`，其余落入 `anyRequest().authenticated()`（`:160`）。
- Spring Boot 默认把 `classpath:/static/` 映射到 URL 根路径 `/`，`application.yml:20-21` 明确注释**不能**设置 `spring.web.resources.static-path-pattern`（会破坏 Swagger UI）。
- 因此把文件放在 `static/vendor/`、页面引用 `/vendor/xxx.js` 时，URL 是 `/vendor/xxx.js`——**不匹配** `/*.js`（AntPath `/*.js` 只匹配根级单段），落入认证要求 → 未登录时 401 → 登录页仍然白屏。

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

| 文件 | 源 URL | 版本 |
|---|---|---|
| `static/vendor/vue.global.prod.min.js` | `https://cdn.staticfile.net/vue/3.4.21/vue.global.prod.min.js` | Vue 3.4.21 |
| `static/vendor/element-plus.full.min.js` | `https://cdn.staticfile.net/element-plus/2.6.1/index.full.min.js` | Element Plus 2.6.1 |
| `static/vendor/element-plus.css` | `https://cdn.staticfile.net/element-plus/2.6.1/index.css` | Element Plus 2.6.1 |
| `static/vendor/element-plus-icons.global.min.js` | `https://cdn.staticfile.net/element-plus-icons-vue/2.3.1/global.min.js` | Icons 2.3.1 |

下载后校验：4 个文件非空、大小与源站 `Content-Length` 一致、内容首行/头部含版本标识（如 `Vue.js v3.4.21`）。**下载完成即提交 git**，之后构建、部署全程不依赖外网。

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
| `login.html:7,34,35` | 3 处；unpkg 无版本 → 固定版本的本地文件 |
| `mcp-status.html` | 不改（无外链） |

### 3.3 后端放行（2 处）

- `SecurityConfig.java:121` 附近新增：
  ```java
  auth.requestMatchers(new AntPathRequestMatcher("/vendor/**")).permitAll();
  ```
  必须放在 `anyRequest().authenticated()`（`:163`）之前；位置与其余静态资源放行（`:121-125`）并列。
- `WebMvcConfig.java:26` 的 `excludePathPatterns` 追加 `/vendor/**`，使静态资源请求不进入 `TenantInterceptor`（该类会读 `X-Tenant-Id` 并可能查库，静态资源无租户语义）。

### 3.4 明确不做

- 不引入 SRI 哈希：资源自托管、随 jar 发版，SRI 只在每次版本升级时制造维护负担而不增加信任边界。
- 不保留 CDN 回退：`onerror` 回退会让模板继续含外链，与"零外网请求"目标冲突。
- 不升级版本、不抽 Thymeleaf 片段、不加构建期下载插件。

---

## 四、数据流

1. 浏览器请求任意页面路由（如 `/login`）→ `SecurityConfig` 已 permitAll 该路由 → Thymeleaf 返回模板。
2. 浏览器解析模板，请求 `/vendor/vue.global.prod.min.js` 等本地 URL。
3. `SecurityConfig` 的 `/vendor/**` 放行 → `WebMvcConfig` 排除租户拦截 → Spring `ResourceHttpRequestHandler` 从 jar 内 `classpath:/static/vendor/` 读文件返回。
4. `Vue` / `ElementPlus` / `ElementPlusIconsVue` 全局对象就绪 → 页面内联脚本正常执行。
5. 全流程零 `http(s)://` 外部请求；同源、同端口，不需要 CORS 配置。

---

## 五、错误处理与回归守卫

### 5.1 失效形态

- 文件漏提交或路径写错 → 浏览器 404 → 框架全局对象缺失 → 白屏。离线环境没有 CDN 兜底，靠下列三层守卫把住，不靠运行时回退。
- 若仅 `/vendor/**` 忘了放行 → 401（不是 404），同样白屏；Java 测试专门锁这一点。

### 5.2 三层守卫

1. **前端静态扫描**（`frontend-tests/test/vendor-localization.test.js`，新增）：
   - 遍历 9 个模板，正则提取 `<script src="...">` / `<link href="...">` 的**属性值**，断言无 `http(s)://`。
   - 只匹配属性值，避免把 `mcp-status.html:2` 的 `xmlns:th="http://www.thymeleaf.org"` 误报为外链。
   - 断言每个 `/vendor/*` 引用在 `static/vendor/` 下有对应文件，且 4 个必需文件都存在且非空。
2. **Java 测试**：
   - `SecurityConfigPageWhitelistTest` 增加 `/vendor/**` 匿名可达断言，沿用其"非 401/403"口径（standalone MockMvc 下无实际静态资源 handler，返回 404 属预期）。
   - 新增 `VendorAssetsTest`：用 `ClassPathResource("static/vendor/...")` 断言 4 个文件在 classpath 存在且 `contentLength() > 0`，防止文件漏进 jar。
3. **手工离线清单**（写入 plan 的验证收口）：断网/无外网 DNS 环境启动容器，逐页打开 9 个页面，浏览器 Network 面板确认零外部域名请求、页面无控制台错误。

---

## 六、测试计划

| 层 | 测试 | 断言 |
|---|---|---|
| 前端 | `vendor-localization.test.js` | 9 页零外链；vendor 引用有对应文件；4 文件存在非空 |
| Java | `company-rag-bootstrap/src/test/.../SecurityConfigPageWhitelistTest.java` 新增用例 | `/vendor/**` 匿名请求非 401/403 |
| Java | `company-rag-web/src/test/.../VendorAssetsTest.java`（新建，资源在本模块 classpath） | 4 个 `ClassPathResource("static/vendor/...")` 存在且非空 |
| 手工 | 断网逐页 | 9 页可打开、零外网请求、零控制台错误 |

验证命令：
- `cd frontend-tests && node --test`
- `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`
- `mvn -o -q -pl company-rag-web test -Dtest=VendorAssetsTest`

---

## 七、风险与登记

1. **login 页版本切换**：从 unpkg 最新版（无版本）切到 3.4.21 / 2.6.1，组件行为可能有细微差异；手工清单必须覆盖登录流程（含 `show-password` 输入框）。
2. **Icons 版本与 EP 版本不同**：Icons 2.3.1 ≠ Element Plus 2.6.1，这是现状（7 页已如此），本次不改；不把它误判为本地化引入的缺陷。
3. **未来升级**：vendor 文件名不带版本，升级时必须同时更新文件内容与 §3.1 的版本记录；前端测试只校验存在性，不校验版本内容。
4. **SRI/完整性**：自托管资源随 jar 发版，信任边界是构建产物本身，不引入 SRI（见 §3.4）。
5. **`anyRequest().authenticated()` 顺序**：新增放行必须在其之前，否则静默失效；Java 测试锁死。
6. **范围外**：CDN 资源的 HTTP 缓存头、压缩、HTTP/2 优化等性能项不在本次范围。
