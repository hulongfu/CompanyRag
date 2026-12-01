# 前端第三方资源本地化（内网离线可用）— 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: 使用 `subagent-driven-development`（推荐）或 `executing-plans` 逐 Task 实施；步骤使用 `- [ ]` 复选框跟踪，每个 Task 结束即提交一个 commit。

**Goal:** 把 8 个页面模板的 4 个外网 CDN 依赖改为随 jar 分发的 `/vendor/*` 本地资源，使内网/离线部署不再整站白屏，且页面内联脚本逐字不变。

**Architecture:** 4 个资源文件逐字节提交到 `company-rag-web/src/main/resources/static/vendor/`，模板只替换 `src`/`href` 字符串；`SecurityConfig` 增加 `/vendor/**` permitAll、`WebMvcConfig` 的 `excludePathPatterns` 追加 `/vendor/**`；三层守卫（前端静态扫描、Java 白名单用例、`VendorAssetsTest` 字节/SHA256）锁定"零外链 + 匿名可达 + 字节一致"。不改任何业务行为、不升级第三方版本、不引入构建期下载插件。

**Tech Stack:** Spring Security `AntPathRequestMatcher`、Spring Boot 静态资源 `classpath:/static/`、Maven 多模块 reactor、JUnit 5 + AssertJ + `ClassPathResource`、Node 内置 `node:test` + `node:crypto`、Git `.gitattributes -text`、Python `zipfile`（jar 内校验）。

---

Spec: `docs/superpowers/specs/2026-12-01-cdn-localization-design.md`（v3，用户已复核通过，commit `15bcef7`）
Plan: **v2**（按第二轮审核修订：回滚范围/工作目录陷阱/许可生成失败中断/扫描口径；v1 commit `fb0fa56`）
起点：HEAD `fb0fa56`（计划 v1），工作区干净。
验证策略：窄范围——只跑本次新增/改动的测试类与 `frontend-tests` 的 `node --test`；不跑全仓套件。
边界：本计划只新增静态资源与测试、改 8 个模板的属性值、改 2 处后端放行、改 1 条 `.gitattributes`；**不 push**，不动数据库，不改任何页面内联脚本。

## 改动清单（文件结构）

| 文件 | 类型 | 职责 |
|---|---|---|
| `company-rag-web/src/main/resources/static/vendor/vue.global.prod.min.js` | 新增 | Vue 3.4.21 global prod 构建，逐字节等于源站 |
| `company-rag-web/src/main/resources/static/vendor/element-plus.full.min.js` | 新增 | Element Plus 2.6.1 full 构建 |
| `company-rag-web/src/main/resources/static/vendor/element-plus.css` | 新增 | Element Plus 2.6.1 样式 |
| `company-rag-web/src/main/resources/static/vendor/element-plus-icons.global.min.js` | 新增 | Icons 2.3.1（9 页零引用，按 §0 逐字等价判据保留） |
| `company-rag-web/src/main/resources/static/vendor/NOTICE.txt` | 新增 | 三个 MIT 许可全文 + 打包内第三方声明说明；`.txt` 规避 `.dockerignore` 的 `*.md` |
| `.gitattributes` | 修改 | 追加 1 行 `company-rag-web/src/main/resources/static/vendor/** -text` |
| `company-rag-web/src/main/resources/templates/{index,admin,documents,eval,workflow-definitions,approval-center,audit-log,login}.html` | 修改 | 29 处 `src`/`href` 换 `/vendor/*`；`mcp-status.html` 不改 |
| `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/config/SecurityConfig.java` | 修改 | `:126` 后加 `/vendor/**` permitAll（在 `:163` `anyRequest()` 之前） |
| `company-rag-web/src/main/java/com/company/rag/web/config/WebMvcConfig.java` | 修改 | `:26` 排除列表末尾加 `"/vendor/**"` |
| `frontend-tests/test/vendor-localization.test.js` | 新增 | 9 页零外链、精确同名、4 文件字节/SHA256、防假绿自测 |
| `company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/config/SecurityConfigPageWhitelistTest.java` | 修改 | 加 1 个 `/vendor/**` 匿名可达用例 |
| `company-rag-web/src/test/java/com/company/rag/web/VendorAssetsTest.java` | 新增 | 4 个 `ClassPathResource` 字节/SHA256 断言 |

## 前置决策（已定，实施时不再讨论）

1. **方案 A**（spec §2.1）：资源随 jar 分发 + 模板改路径 + 两处放行。不抽 Thymeleaf 片段、不做 Nginx 反代、不加 SRI、不保留 CDN 回退。
2. **4 个文件逐字节等于源站**，基线（2026-12-01 重新下载复验，与 spec §3.1 完全一致）：

   | 文件 | 字节数 | SHA256 |
   |---|---|---|
   | `vue.global.prod.min.js` | 144109 | `173e4a0c8fa4c5af6ae229174a2841f0644f5b2a0c4f4cb5a49de418c15c17e4` |
   | `element-plus.full.min.js` | 951787 | `3bf23bf41a921fbb0cebfa2861002507a0c605977848dc5e29715a03139a10fb` |
   | `element-plus.css` | 319600 | `39cb8b2fe02b818cc64e24e410faccc9638263c6433e00ae575649435b685eed` |
   | `element-plus-icons.global.min.js` | 217769 | `6c28d4df4693988a29789d7e640315d47b7c86e7d824464c9fdd94a87ce9ee8d` |

   **不得删 `ep.js` 末尾的 `//# sourceMappingURL=index.full.min.js.map`、不得加版权头、不得格式化**：实测删除后为 951745 字节 / SHA `979cc738686d86c6cdac4c698c689ebf1d077edca049422fc1e0a409e98963b7`，与两层 SHA256 守卫冲突。许可只放独立 `NOTICE.txt`。
3. **`.gitattributes` 必须先于 vendor 文件首次 `git add`**。本机 `core.autocrlf=true`，临时仓库实验证实：规则先提交时 blob 保留 `0d 0a`，无规则时转成 `0a`；若文件曾在无规则时被 add，补规则后仅再 `git add` 会因 stat 缓存跳过重算。Task 4 因此把 `.gitattributes` 拆成**独立 commit**，并在 add 后用 `git cat-file -p :<path> | sha256sum` 校验 index 内 blob。
4. **模板用 Node 字符串级替换，保持行尾**。`git ls-files --eol` 实测模板 index=LF、工作树=CRLF；脚本用 `readFileSync(path,'utf8')` / `writeFileSync(path, text, 'utf8')` 只替换 7 个 URL 字面量，不做 `\r\n` 归一化，Git 提交时按既有规则归一化为 LF，`git diff` 只剩 URL 行。改后 29 个引用全部 `/vendor/`（改前实测 29 个外链）。`mcp-status.html` 跳过。
5. **web 模块测试必须带 `-am`**。2026-12-01 实测：
   - `mvn -o -q -pl company-rag-web test -Dtest=DocumentControllerStatusTest` → **EXIT=1**，`DocumentController.java:136` 找不到 `DocumentStatusVO`（本机 `D:/programFile/ai-repository` 中的 `company-rag-document-1.0.0-SNAPSHOT.jar` 是旧版，缺上轮新增 API）；
   - `mvn -o -q -pl company-rag-web -am test -Dtest=DocumentControllerStatusTest -Dsurefire.failIfNoSpecifiedTests=false` → **EXIT=0**（47 秒）；
   - `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`（无 `-am`）→ **EXIT=0**（5 用例基线）。
   因此 bootstrap 用无 `-am` 命令，web 用 `-am + -Dsurefire.failIfNoSpecifiedTests=false`。**这是对本 spec §六「命令前提」一句的实证补正**：spec 原写「两条命令能跑通」，实际只有 bootstrap 一条成立；该句已在实施收尾时订正为「仅 bootstrap 一条成立、web 须带 `-am`」（见 spec §六「命令前提」），此处保留补正记录以免丢失推导依据。
6. **login 页版本跨度实测**（2026-12-01，实施前基线）：`https://unpkg.com/vue@3/dist/vue.global.prod.js` → `vue@3.5.46`；`https://unpkg.com/element-plus/dist/index.full.min.js` 与 `index.css` → `element-plus@2.14.9`。本地固定为 3.4.21 / 2.6.1，跨度大于 spec §七.1 预估的"可能 2.8+"。按 spec 判据照常固定，但**手工清单把登录流程与样式列为重点验收项**；若验收发现明显错位，需回到 spec 讨论，不在实施中擅自换版本。
7. **fat jar 冒烟分两层**：jar 内字节/SHA 校验（Task 7，可自动化，必做）；HTTP `curl 200`（依赖 PG/Redis 等运行环境，本轮若无可用环境则如实记为"未实测"，不假绿）。`VendorAssetsTest` 只覆盖 `target/classes → web jar`，覆盖不到 `app.jar!/BOOT-INF/lib/` 嵌套解析。
8. **注释文案**：`index.html:11`「Element Plus Icons 使用独立的包」仍准确，保留不动；`index.html:7`「使用国内 CDN 镜像」在本地化后失实，实施收尾时按 spec §七.9 的先决条件处理（先补 spec §七.9 说明 HTML 注释不参与渲染、不改变 §0 判据，再改注释），只改注释文本、不动资源引用与脚本顺序。
9. **基线环境**：`(cd frontend-tests && node --test)` 实测 **42/42 全绿**（Node v22.22.2）；`mvn -o -q -pl company-rag-bootstrap -am package -Dmaven.test.skip=true` 实测 **EXIT=0**（56 秒），产出 `company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar`；本机 Python 3.14.3、unzip 6.00、`core.autocrlf=true` 均可用。

---

## 任务顺序（TDD）

### Task 1 — 红：前端静态扫描守卫

**Files:**
- Create: `frontend-tests/test/vendor-localization.test.js`

- [x] **Step 1: 写测试**（完整内容如下）

```js
/**
 * 前端第三方资源本地化回归（spec §5.2 第 1 条）。
 * 从生产模板现场抽取 src/href 属性值求值，杜绝「零匹配即通过」的假绿。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { dirname, join, basename } from 'node:path';

const HERE = dirname(fileURLToPath(import.meta.url));
const RESOURCES = join(HERE, '..', '..', 'company-rag-web', 'src', 'main', 'resources');
const TEMPLATES_DIR = join(RESOURCES, 'templates');
const VENDOR_DIR = join(RESOURCES, 'static', 'vendor');

/** spec §3.1 实测基线：[字节数, SHA256] */
const BASELINE = {
    'vue.global.prod.min.js': [144109, '173e4a0c8fa4c5af6ae229174a2841f0644f5b2a0c4f4cb5a49de418c15c17e4'],
    'element-plus.full.min.js': [951787, '3bf23bf41a921fbb0cebfa2861002507a0c605977848dc5e29715a03139a10fb'],
    'element-plus.css': [319600, '39cb8b2fe02b818cc64e24e410faccc9638263c6433e00ae575649435b685eed'],
    'element-plus-icons.global.min.js': [217769, '6c28d4df4693988a29789d7e640315d47b7c86e7d824464c9fdd94a87ce9ee8d'],
};

/** 只取 <script src> / <link href> 的属性值；单/双引号、大小写标签与属性名都支持 */
function extractAssetRefs(html) {
    const refs = [];
    const re = /<(?:script|link)\b[^>]*?\b(?:src|href)\s*=\s*(["'])(.*?)\1/gi;
    let match;
    while ((match = re.exec(html)) !== null) {
        refs.push(match[2]);
    }
    return refs;
}

/** 剥离 ?query 与 #fragment 后取文件名，兼容 §七.3 的 ?v= 升级 */
function fileNameOf(ref) {
    return basename(ref.split('?')[0].split('#')[0]);
}

const templateNames = readdirSync(TEMPLATES_DIR).filter((name) => name.endsWith('.html')).sort();
const pages = templateNames.map((name) => [name, readFileSync(join(TEMPLATES_DIR, name), 'utf8')]);

test('扫描覆盖 9 个模板，8 页共 29 个资源引用（防零匹配假绿）', () => {
    assert.equal(templateNames.length, 9);
    const counts = pages.map(([name, html]) => [name, extractAssetRefs(html).length]);
    assert.equal(counts.find(([n]) => n === 'mcp-status.html')[1], 0);
    assert.equal(counts.reduce((sum, [, n]) => sum + n, 0), 29);
    for (const [name, n] of counts) {
        if (name !== 'mcp-status.html') assert.ok(n >= 3, `${name} 只提取到 ${n} 个引用`);
    }
});

test('正则自测：单引号 / 大写标签与属性名 / query 剥离都生效', () => {
    const html = `<SCRIPT SRC='https://evil.example/a.js?v=1'></SCRIPT>\n<LINK HREF="https://evil.example/b.css">`;
    assert.deepEqual(extractAssetRefs(html), [
        'https://evil.example/a.js?v=1',
        'https://evil.example/b.css',
    ]);
    assert.equal(fileNameOf('/vendor/a.js?v=2.7.0#x'), 'a.js');
});

test('9 页 src/href 属性值零 http(s)://，mcp-status 的 xmlns:th 不被误报', () => {
    const mcp = pages.find(([n]) => n === 'mcp-status.html')[1];
    assert.match(mcp, /xmlns:th="http:\/\/www\.thymeleaf\.org"/);
    for (const [name, html] of pages) {
        for (const ref of extractAssetRefs(html)) {
            assert.doesNotMatch(ref, /^https?:\/\//i, `${name} 仍有外链 ${ref}`);
        }
    }
});

test('所有资源引用都指向 /vendor/ 且文件精确同名存在（大小写敏感）', () => {
    assert.ok(existsSync(VENDOR_DIR), 'static/vendor/ 目录不存在');
    const real = new Set(readdirSync(VENDOR_DIR));
    for (const [name, html] of pages) {
        for (const ref of extractAssetRefs(html)) {
            assert.ok(ref.startsWith('/vendor/'), `${name} 引用非 /vendor/: ${ref}`);
            assert.ok(real.has(fileNameOf(ref)), `${name} 引用 ${ref} 在 vendor 目录无精确同名文件`);
        }
    }
});

for (const [file, [bytes, sha256]] of Object.entries(BASELINE)) {
    test(`${file}: 字节数与 SHA256 等于 spec §3.1 基线`, () => {
        const path = join(VENDOR_DIR, file);
        assert.ok(existsSync(path), `${path} 不存在`);
        const buf = readFileSync(path);
        assert.equal(buf.length, bytes);
        assert.equal(createHash('sha256').update(buf).digest('hex'), sha256);
    });
}
```

- [x] **Step 2: 跑测试确认红**

Run: `(cd frontend-tests && node --test)`
Expected: 既有 42 用例全绿；新增 8 个用例中「9 页零 http(s)」「指向 /vendor」「精确同名」与 4 个 SHA256 用例 **FAIL**（模板仍是 CDN URL、`static/vendor/` 不存在）；「覆盖 9 模板 / 29 引用」「正则自测」应为绿——它们专门防"正则零匹配即通过"的假绿。

- [x] **Step 3: 提交**

```bash
git add frontend-tests/test/vendor-localization.test.js
git commit -m "test(frontend): 新增 CDN 本地化静态扫描守卫（红）"
```

### Task 2 — 红：`/vendor/**` 匿名可达用例

**Files:**
- Modify: `company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/config/SecurityConfigPageWhitelistTest.java`（在 `:131-139` 的 `everyPageControllerRouteIsPermittedAnonymously` 之后、`:142` 的 `declaredPageRoutes()` 之前插入）

- [x] **Step 1: 加用例**

```java
    @Test
    void vendorAssetsAreReachableWithoutAuthentication() throws Exception {
        int httpStatus = mockMvc().perform(get("/vendor/vue.global.prod.min.js"))
                .andReturn().getResponse().getStatus();
        assertThat(httpStatus)
                .as("/vendor/** 静态资源必须匿名可达（standalone 下 404 属预期，401/403 即放行规则缺失）")
                .isNotEqualTo(401)
                .isNotEqualTo(403);
    }
```

`assertThat`（`:29`）与 `get`（`:31`）已有 import，无需新增。**断言只排除 401/403，不要断言 200 或 404**：standalone MockMvc 只挂 `PageController`，无静态资源 handler。

- [x] **Step 2: 跑测试确认红**

Run: `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`
Expected: 新增用例 **FAIL**，实得 401（`/vendor/**` 落入 `:163` `anyRequest().authenticated()`）；其余 5 用例全绿。

- [x] **Step 3: 提交**

```bash
git add company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/config/SecurityConfigPageWhitelistTest.java
git commit -m "test(bootstrap): 新增 /vendor/** 匿名可达断言（红）"
```

### Task 3 — 红：`VendorAssetsTest`

**Files:**
- Create: `company-rag-web/src/test/java/com/company/rag/web/VendorAssetsTest.java`

- [x] **Step 1: 写测试**（完整内容如下）

```java
package com.company.rag.web;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 静态资源随包守卫（spec §5.2 第 2 条）。
 * 口径：只证明资源已复制进 target/classes 且能被 classpath 读到、字节与源站一致；
 * 最终 fat jar 的 BOOT-INF/lib 嵌套解析由 Task 7 的 jar 内校验与 HTTP 冒烟覆盖。
 */
class VendorAssetsTest {

    private record Expected(long bytes, String sha256) {}

    private static final Map<String, Expected> BASELINE = new LinkedHashMap<>();

    static {
        BASELINE.put("vue.global.prod.min.js", new Expected(144109L,
                "173e4a0c8fa4c5af6ae229174a2841f0644f5b2a0c4f4cb5a49de418c15c17e4"));
        BASELINE.put("element-plus.full.min.js", new Expected(951787L,
                "3bf23bf41a921fbb0cebfa2861002507a0c605977848dc5e29715a03139a10fb"));
        BASELINE.put("element-plus.css", new Expected(319600L,
                "39cb8b2fe02b818cc64e24e410faccc9638263c6433e00ae575649435b685eed"));
        BASELINE.put("element-plus-icons.global.min.js", new Expected(217769L,
                "6c28d4df4693988a29789d7e640315d47b7c86e7d824464c9fdd94a87ce9ee8d"));
    }

    @Test
    void allVendorAssetsArePresentWithExactBytesAndSha256() throws Exception {
        assertThat(BASELINE).hasSize(4);
        for (Map.Entry<String, Expected> entry : BASELINE.entrySet()) {
            ClassPathResource resource =
                    new ClassPathResource("static/vendor/" + entry.getKey());
            assertThat(resource.exists())
                    .as("classpath 缺少 %s", entry.getKey())
                    .isTrue();
            assertThat(resource.contentLength())
                    .as("%s 字节数", entry.getKey())
                    .isEqualTo(entry.getValue().bytes());
            try (InputStream in = resource.getInputStream()) {
                assertThat(sha256(in))
                        .as("%s SHA256", entry.getKey())
                        .isEqualTo(entry.getValue().sha256());
            }
        }
    }

    private static String sha256(InputStream in) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
```

- [x] **Step 2: 跑测试确认红**

Run: `mvn -o -q -pl company-rag-web -am test -Dtest=VendorAssetsTest -Dsurefire.failIfNoSpecifiedTests=false`
Expected: **FAIL**，`classpath 缺少 vue.global.prod.min.js`（`static/vendor/` 尚不存在）。命令必须带 `-am`（前置决策 5），耗时约 50 秒。

- [x] **Step 3: 提交**

```bash
git add company-rag-web/src/test/java/com/company/rag/web/VendorAssetsTest.java
git commit -m "test(web): 新增 vendor 资源字节/SHA256 守卫（红）"
```

### Task 4 — 绿：`.gitattributes` 先行 → 下载 4 资源 → `NOTICE.txt`

**Files:**
- Modify: `.gitattributes`
- Create: `company-rag-web/src/main/resources/static/vendor/` 下 5 个文件

- [x] **Step 1: 先只改 `.gitattributes` 并单独提交**（顺序是硬约束，见前置决策 3）

在现有两条规则之后追加一行：

```
company-rag-web/src/main/resources/static/vendor/** -text
```

```bash
git add .gitattributes
git commit -m "chore(git): vendor 目录标记 -text 防止 CRLF 破坏 SHA256 基线"
```

- [x] **Step 2: 下载 4 个资源**（源 URL 与 spec §3.1 一致；`--fail` 防止把 404 页面写成资源）

```bash
cd company-rag-web/src/main/resources/static
mkdir -p vendor && cd vendor
curl -sS -L --fail -o vue.global.prod.min.js https://cdn.staticfile.net/vue/3.4.21/vue.global.prod.min.js
curl -sS -L --fail -o element-plus.full.min.js https://cdn.staticfile.net/element-plus/2.6.1/index.full.min.js
curl -sS -L --fail -o element-plus.css https://cdn.staticfile.net/element-plus/2.6.1/index.css
curl -sS -L --fail -o element-plus-icons.global.min.js https://cdn.staticfile.net/element-plus-icons-vue/2.3.1/global.min.js
```

Expected: 4 条命令均静默成功；2026-12-01 实测 4 个 URL 均 HTTP 200。

- [x] **Step 3: 校验字节数与 SHA256**

```bash
wc -c vue.global.prod.min.js element-plus.full.min.js element-plus.css element-plus-icons.global.min.js
sha256sum vue.global.prod.min.js element-plus.full.min.js element-plus.css element-plus-icons.global.min.js
```

Expected: `144109 / 951787 / 319600 / 217769`，SHA256 与前置决策 2 表格逐字一致。**任何一项不符即停止，不得"先改测试常量让它变绿"。**

- [x] **Step 4: 生成 `NOTICE.txt`**（三个 LICENSE URL 均实测 200；Element Plus 的 npm 包内无 LICENSE，取官方仓库 v2.6.1 标签）

```bash
set -e
NOTICE_TMP=$(mktemp)
{
  printf 'Third-party notices for bundled frontend assets (CompanyRag)\n\n'
  printf '%s\n' '=== Vue 3.4.21 — MIT ==='
  curl -sS -L --fail https://unpkg.com/vue@3.4.21/LICENSE
  printf '\n%s\n' '=== Element Plus 2.6.1 — MIT ==='
  curl -sS -L --fail https://cdn.jsdelivr.net/gh/element-plus/element-plus@v2.6.1/LICENSE
  printf '\n%s\n' '=== Element Plus Icons Vue 2.3.1 — MIT ==='
  curl -sS -L --fail https://unpkg.com/@element-plus/icons-vue@2.3.1/LICENSE
  printf '\n%s\n' 'Note: element-plus.full.min.js is distributed byte-for-byte as published. Third-party license notices bundled inside that file (lodash, underscore, openjsf, etc.) are preserved verbatim; no byte of the four vendor assets was modified.'
} > "$NOTICE_TMP"
[ "$(grep -c 'MIT License' "$NOTICE_TMP")" -eq 3 ] || { echo 'NOTICE 许可段不足 3 段，停止' >&2; exit 1; }
mv "$NOTICE_TMP" NOTICE.txt
```

Expected: `set -e` + `--fail` 保证任一 URL 失败立即中止（不会留下残缺 `NOTICE.txt`）；`grep -c 'MIT License'` 实测为 3（Vue/Icons 为 `The MIT License (MIT)`、Element Plus 为 `MIT License`，三者均含该子串）；用 `.txt` 是因为 `.dockerignore` 有 `*.md` + `!README.md` 排除规则。**不要把版权头写进 4 个资源文件本体。**

- [x] **Step 5: `git add` 后校验 index 内 blob 哈希**（防 stat 缓存导致 `-text` 未生效）

```bash
cd "$(git rev-parse --show-toplevel)"
git add company-rag-web/src/main/resources/static/vendor
for f in vue.global.prod.min.js element-plus.full.min.js element-plus.css element-plus-icons.global.min.js; do
  printf '%-42s ' "$f"
  git cat-file -p :company-rag-web/src/main/resources/static/vendor/$f | sha256sum | cut -d' ' -f1
done
```

Expected: 4 行 SHA256 与前置决策 2 表格完全一致。若不一致，说明文件在本步骤之前已被 add 过（CRLF 被转成 LF），执行：

```bash
git rm --cached -r company-rag-web/src/main/resources/static/vendor
git add company-rag-web/src/main/resources/static/vendor
```

然后重跑本步骤直到 4 行一致。

- [x] **Step 6: 确认 SHA256 相关用例转绿**

Run: `(cd frontend-tests && node --test)`
Expected: Task 1 里 4 个 SHA256 用例转绿；「零 http(s)」「指向 /vendor」「精确同名」仍红（由 Task 5 负责）。
Run: `mvn -o -q -pl company-rag-web -am test -Dtest=VendorAssetsTest -Dsurefire.failIfNoSpecifiedTests=false`
Expected: `VendorAssetsTest` 转绿（4 组字节/SHA 断言全过）。

- [x] **Step 7: 提交**

```bash
git commit -m "feat(web): 内置 4 个前端 vendor 资源与第三方许可声明"
```

### Task 5 — 绿：8 个模板替换 `src`/`href`

**Files:**
- Modify: `company-rag-web/src/main/resources/templates/` 下 8 个 `.html`（`mcp-status.html` 不改）

- [x] **Step 1: 记录 login 版本差异基线**（spec §七.1）

Run:
```bash
for u in "https://unpkg.com/vue@3/dist/vue.global.prod.js" "https://unpkg.com/element-plus/dist/index.full.min.js" "https://unpkg.com/element-plus/dist/index.css"; do
  curl -sS -L --max-time 30 -o /dev/null -w '%{http_code} %{url_effective}\n' "$u"
done
```
Expected（2026-12-01 实测）: `200 https://unpkg.com/vue@3.5.46/dist/vue.global.prod.js`、`200 https://unpkg.com/element-plus@2.14.9/dist/index.full.min.js`、`200 https://unpkg.com/element-plus@2.14.9/dist/index.css`。把实际输出记入提交说明或交付记录；本地固定为 3.4.21 / 2.6.1。

- [x] **Step 2: 执行字节/字符串级替换**（仓库根目录执行，`node` 已实测 v22.22.2）

```bash
node --input-type=module - <<'JS'
import { readFileSync, writeFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';

const base = 'company-rag-web/src/main/resources/templates';
const mapping = {
    'https://cdn.staticfile.net/element-plus/2.6.1/index.css': '/vendor/element-plus.css',
    'https://cdn.staticfile.net/vue/3.4.21/vue.global.prod.min.js': '/vendor/vue.global.prod.min.js',
    'https://cdn.staticfile.net/element-plus/2.6.1/index.full.min.js': '/vendor/element-plus.full.min.js',
    'https://cdn.staticfile.net/element-plus-icons-vue/2.3.1/global.min.js': '/vendor/element-plus-icons.global.min.js',
    'https://unpkg.com/element-plus/dist/index.css': '/vendor/element-plus.css',
    'https://unpkg.com/vue@3/dist/vue.global.prod.js': '/vendor/vue.global.prod.min.js',
    'https://unpkg.com/element-plus/dist/index.full.min.js': '/vendor/element-plus.full.min.js',
};
const changed = [];
for (const name of readdirSync(base).filter((n) => n.endsWith('.html')).sort()) {
    if (name === 'mcp-status.html') continue;
    const path = join(base, name);
    const original = readFileSync(path, 'utf8');
    let updated = original;
    for (const [oldUrl, newUrl] of Object.entries(mapping)) {
        updated = updated.split(oldUrl).join(newUrl);
    }
    if (updated !== original) {
        writeFileSync(path, updated, 'utf8');
        changed.push(name);
    }
}
console.log('changed:', changed.join(', '));
if (changed.length !== 8) throw new Error(`预期 8 页被改，实际 ${changed.length} 页`);
JS
```

Expected: 打印 8 个文件名（admin / approval-center / audit-log / documents / eval / index / login / workflow-definitions）。脚本只替换 URL 字面量，保留 CRLF 与所有内联脚本、注释。

- [x] **Step 3: 三条静态校验**

```bash
grep -rn -E "(src|href)=['\"]https?://" company-rag-web/src/main/resources/templates/ || echo "零外链 OK"
grep -rho -E '(src|href)="/vendor/[^"]*"' company-rag-web/src/main/resources/templates/ | wc -l
git diff --stat -- company-rag-web/src/main/resources/templates/
```

Expected: 第一条只输出「零外链 OK」；第二条输出 `29`；第三条只列出 8 个模板，每个文件改动行数 1–4 行（无整文件重写）。

- [x] **Step 4: 前端测试转绿 + 模板同步**

Run: `(cd frontend-tests && node --test)`
Expected: **50/50 全绿**（42 既有 + 8 新增）。
Run: `mvn -o -q -pl company-rag-web resources:resources`
Expected: EXIT=0，`target/classes/templates/` 与源模板一致。

- [x] **Step 5: 提交**

```bash
git add company-rag-web/src/main/resources/templates
git commit -m "feat(frontend): 8 页资源引用切换为本地 /vendor/*"
```

### Task 6 — 绿：两处后端放行

**Files:**
- Modify: `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/config/SecurityConfig.java`
- Modify: `company-rag-web/src/main/java/com/company/rag/web/config/WebMvcConfig.java`

- [x] **Step 1: `SecurityConfig.java` 在 `:126` 之后插入一行**（与 `:121-126` 静态资源放行并列，必须在 `:163` `anyRequest().authenticated()` 之前）

```java
                auth.requestMatchers(new AntPathRequestMatcher("/vendor/**")).permitAll();
```

- [x] **Step 2: `WebMvcConfig.java:26` 的 `excludePathPatterns(...)` 参数末尾追加 `"/vendor/**"`**（其余条目原样保留）

改动前该行末尾为 `..., "/actuator/**");`，改动后为：

```java
                .excludePathPatterns("/login", "/css/**", "/js/**", "/favicon.ico", "/static/**", "/assets/**", "/webjars/**", "/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs/**", "/api-docs", "/actuator/**", "/vendor/**");
```

- [x] **Step 3: 白名单用例转绿**

Run: `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`
Expected: **6/6 全绿**（新增用例实得 404，`isNotEqualTo(401/403)` 通过）；既有 `businessApiStillRequiresAuthentication` 与 `undeclaredRootHtmlPathRequiresAuthentication` 仍绿，证明放行没有放宽到 `/api/**` 或任意 `.html`。

- [x] **Step 4: 提交**

```bash
git add company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/config/SecurityConfig.java company-rag-web/src/main/java/com/company/rag/web/config/WebMvcConfig.java
git commit -m "feat(security): 放行 /vendor/** 静态资源并排除租户拦截"
```

### Task 7 — 验证收口、fat jar 与手工清单

**Files:** 无新增源文件；产出验证记录。

- [x] **Step 1: 三层自动化守卫全绿**

```bash
(cd frontend-tests && node --test)
mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest
mvn -o -q -pl company-rag-web -am test -Dtest=VendorAssetsTest -Dsurefire.failIfNoSpecifiedTests=false
```

Expected: 50/50、6/6、`VendorAssetsTest` 全绿；第三条必须带 `-am`（前置决策 5）。

- [x] **Step 2: 构建 fat jar**

```bash
mvn -o -q -pl company-rag-bootstrap -am package -Dmaven.test.skip=true
ls -1 company-rag-bootstrap/target/*.jar
```

Expected: EXIT=0；产出 `company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar`。

- [x] **Step 3: 校验嵌套 jar 内 4 个资源字节/SHA**（覆盖 `VendorAssetsTest` 盲区，spec §5.2 第 3 条）

```bash
python - <<'PY'
import zipfile, io, hashlib, glob
jar = glob.glob('company-rag-bootstrap/target/*.jar')[0]
expected = {
    'static/vendor/vue.global.prod.min.js': (144109, '173e4a0c8fa4c5af6ae229174a2841f0644f5b2a0c4f4cb5a49de418c15c17e4'),
    'static/vendor/element-plus.full.min.js': (951787, '3bf23bf41a921fbb0cebfa2861002507a0c605977848dc5e29715a03139a10fb'),
    'static/vendor/element-plus.css': (319600, '39cb8b2fe02b818cc64e24e410faccc9638263c6433e00ae575649435b685eed'),
    'static/vendor/element-plus-icons.global.min.js': (217769, '6c28d4df4693988a29789d7e640315d47b7c86e7d824464c9fdd94a87ce9ee8d'),
}
with zipfile.ZipFile(jar) as outer:
    inner_names = [n for n in outer.namelist() if n.startswith('BOOT-INF/lib/company-rag-web-')]
    assert len(inner_names) == 1, inner_names
    with zipfile.ZipFile(io.BytesIO(outer.read(inner_names[0]))) as inner:
        for path, (size, sha) in expected.items():
            data = inner.read(path)
            assert len(data) == size, (path, len(data), size)
            assert hashlib.sha256(data).hexdigest() == sha, path
            print(path, size, 'OK')
PY
```

Expected: 4 行 `... OK`。这条证明资源在 `BOOT-INF/lib/company-rag-web-*.jar!/static/vendor/`，不是仅存在于 `target/classes`。

- [x] **Step 4: HTTP 冒烟（需运行环境）**

启动打包后的 fat jar 或镜像（PG/Redis 等内网依赖齐备），然后：

```bash
curl -sI http://localhost:8080/vendor/vue.global.prod.min.js
curl -s http://localhost:8080/vendor/vue.global.prod.min.js | wc -c
```

Expected: `HTTP/1.1 200`、`Content-Type: application/javascript`（或 `text/javascript`）、字节数 `144109`。**未登录状态**执行（验证 permitAll）。若本机无可用运行环境，在交付记录中如实标注「HTTP 冒烟未实测，待部署环境执行」，不得以 Step 3 的静态校验冒充。

- [x] **Step 5: 手工离线清单**（见下节）逐条勾选，异常项记录到交付说明。

- [x] **Step 6: 收口**

```bash
git status --porcelain
git log --oneline -8
```

Expected: 工作区干净（无未提交改动），8 个左右新 commit，**未 push**。

---

## 手工离线清单（spec §5.2 第 3 条）

**资源层（本设计验收主体，断外网 DNS 环境）**

- [ ] 启动应用后，逐个打开 9 个页面路由：`/`、`/login`、`/documents`、`/admin`、`/eval`、`/approval-center`、`/mcp-status`、`/workflow-definitions`、`/audit-log.html`
- [ ] 每页 Network 面板：**零外部域名请求**（无 `cdn.staticfile.net` / `unpkg.com`）
- [ ] 4 个 `/vendor/*` 请求均 200，响应字节数分别为 144109 / 951787 / 319600 / 217769
- [ ] **除 `index.full.min.js.map` 外零 404**（该 source map 只在 DevTools 打开时请求，属预期）
- [ ] 控制台无 `ReferenceError` / `Uncaught`，`Vue`、`ElementPlus` 全局对象可用
- [ ] 未登录状态直接请求 `/vendor/vue.global.prod.min.js` 返回 200 而非 401（双重确认 permitAll）

**页面层（内网 PG/Redis 齐备、外部 LLM 不可达时再验）**

- [ ] 9 页框架渲染完成、无 JS 异常；`/api/**` 失败单独记录，不判为本设计回归
- [ ] **登录流程**：输入账号密码 → 登录成功并跳转；`show-password` 切换生效
- [ ] **登录页样式重点核对**：`el-form` / `el-form-item` / `el-input` / `el-button` 无错位、无样式丢失（unpkg 实测 2.14.9 → 本地 2.6.1，跨度大）
- [ ] 其余 7 页的表格/表单/弹窗等 Element Plus 组件渲染正常（本地版本与这 7 页原用版本一致，理论上零差异）

---

## 验证收口（命令汇总）

| 层 | 命令 | 绿的标准 |
|---|---|---|
| 前端 | `(cd frontend-tests && node --test)` | 50/50 全绿（42 既有 + 8 新增）；基线实测 42/42 |
| bootstrap | `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest` | 6/6 全绿；本机基线实测 EXIT=0 |
| web | `mvn -o -q -pl company-rag-web -am test -Dtest=VendorAssetsTest -Dsurefire.failIfNoSpecifiedTests=false` | 4 组字节/SHA 断言全绿；**`-am` 必带**，不带实测 EXIT=1 |
| 模板同步 | `mvn -o -q -pl company-rag-web resources:resources` | EXIT=0 |
| fat jar | `mvn -o -q -pl company-rag-bootstrap -am package -Dmaven.test.skip=true` + 上述 `python zipfile` 脚本 | 打包命令本机实测 EXIT=0（56s，产出 `company-rag-bootstrap-1.0.0-SNAPSHOT.jar`）；脚本 4 行 `OK` |
| HTTP | `curl -sI http://localhost:8080/vendor/vue.global.prod.min.js` | 200 + `Content-Type: application/javascript` + 144109 字节（需运行环境） |
| 手工 | 上节清单 | 逐条勾选；未实测项如实标注 |

## 风险点

1. **login 版本跨度大于 spec 预估**：实测 unpkg 解析 Vue 3.5.46 / Element Plus 2.14.9，本地固定 3.4.21 / 2.6.1。基础组件跨版本大体稳定，但样式变量与 DOM 结构可能差异明显；手工清单已列为重点，若验收不通过须回到 spec 讨论，不在实施中擅自换版本。
2. **web 模块不带 `-am` 必失败**：本机 m2 里的 `company-rag-document-1.0.0-SNAPSHOT.jar` 缺 `DocumentStatusVO`，实测 `EXIT=1`。所有 web 模块 Maven 命令都带 `-am` 与 `-Dsurefire.failIfNoSpecifiedTests=false`。
3. **`.gitattributes` 顺序与 stat 缓存**：规则必须在 vendor 首次 `git add` 之前生效；Task 4 拆独立 commit + `git cat-file` blob 校验是硬闸，跳过会让 Windows 本机绿、Linux/CI 红。
4. **资源文件不可做任何字节改动**：删 `sourceMappingURL`、加版权头、格式化、编辑器"保存时转 LF"都会让 SHA256 变红；`NOTICE.txt` 是唯一允许的许可载体。
5. **CRLF 与大小写**：4 个源文件含 CRLF（Vue 4 行、EP JS 72 行、CSS 1 行、Icons 3 行）；Linux 大小写敏感，`readdirSync` 精确同名比对不可用 `fs.existsSync` 替代。
6. **模板行尾**：index=LF / 工作树=CRLF；替换脚本必须保持 CRLF，否则 `git diff` 会出现整文件重写，掩盖真实改动。Step 3 的 `git diff --stat` 是这条的守卫。
7. **29 个引用**：改前实测 29 个外链，改后必须 29 个 `/vendor/*`；前端测试的合计断言既防漏改，也防"正则零匹配即通过"的假绿。
8. **`mcp-status.html:2` 的 `xmlns:th`**：只匹配 `src`/`href` 属性值，不能把它当外链；测试里同时断言该字符串仍在，防止守卫因页面被改而失去意义。
9. **`NOTICE.txt` 不得被误判**：测试只比对"模板引用过的文件名"，不能断言 vendor 目录"恰好 4 个文件"。
10. **`anyRequest()` 顺序**：`SecurityConfig.java:163` 是兜底，新放行必须在 `:121-126` 块内；`WebMvcConfig` 是防御性优化（非必需），但两处一起改才与 spec §3.3 一致。
11. **反向放行不能过宽**：既有 `businessApiStillRequiresAuthentication`、`undeclaredRootHtmlPathRequiresAuthentication` 必须保持绿；若把规则写成 `/**` 会立刻转红。
12. **fat jar 嵌套解析**：`VendorAssetsTest` 只到 `target/classes`；必须做 Step 3 的 `BOOT-INF/lib` 校验，HTTP 冒烟若环境不具备要如实记录，不假绿。
13. **source map 404**：`ep.js` 末尾 `//# sourceMappingURL=index.full.min.js.map` 保留原样；DevTools 打开时的 404 是预期，清单口径为"除 source map 外零 404"。
14. **离线不等于构建离线**：`Dockerfile` 的 `dependency:go-offline` / `apt-get` / `pip3 install` 仍需外网；本设计只消除页面加载期的外网请求，交付说明不得写成"容器可断网构建"。
15. **注释文案过时**：`index.html:7` 原写「使用国内 CDN 镜像」，本地化后失实。实施收尾时按本条先决条件处理——先在 spec 补 §七.9（HTML 注释不参与渲染，不改变 §0 判据），再把注释改为指向本地 `static/vendor/`；只改注释文本，不动资源引用与脚本顺序。
16. **Icons 零引用**：9 页无 `ElementPlusIconsVue` 使用，218KB 属现状冗余；本次按逐字等价保留，不要顺手删 5 个 `<script>` 标签（会破坏 §0 判据）。
17. **提交纪律**：每个 Task 一个 commit、不 push；`git status` 收口必须干净。

## 回滚方案

```bash
# 回滚全部实施提交（保留 spec v3、计划 v1/v2 与更早的文档管道提交）
# 起点必须取「计划 v2 提交」，不能取 spec v3 的 15bcef7 —— 否则会把计划文档本身一起 revert
PLAN_V2=$(git log --format='%H' --fixed-strings --grep='docs(plans): CDN 本地化实施计划 v2' -1)
[ -n "$PLAN_V2" ] || { echo '未找到计划 v2 提交，请手工确认回滚起点' >&2; exit 1; }
git revert --no-commit "${PLAN_V2}..HEAD" && git commit -m "revert: 回滚 CDN 本地化实施"
```

`git revert` 会自动删除本次新增的 4 个 vendor 文件、`NOTICE.txt` 与 2 个新增测试类，无需手工删目录。回滚后模板恢复 CDN 引用、两处放行撤销，离线环境回到"整站白屏"的现状；无数据库变更、无数据丢失。`.gitattributes` 的 `-text` 规则一并 revert（若保留，对未来再引入 vendor 目录无害）。

若只想回退单个环节，按文件类型区分：**修改类**文件（8 个模板、`SecurityConfig.java`、`WebMvcConfig.java`、`.gitattributes`、`SecurityConfigPageWhitelistTest.java`）用 `git checkout "$PLAN_V2" -- <文件路径>` 还原；**新增类**文件（4 个 vendor 资源、`NOTICE.txt`、`VendorAssetsTest.java`、`vendor-localization.test.js`）在该基准点不存在，`git checkout` 会报 `pathspec did not match`，须用 `git rm <文件路径>` 删除。

## 自审记录

- **Spec coverage**：§1.1/§1.2 问题与约束 → 前置决策 1/4/5 与 Task 5/6；§2 方案 A → 前置决策 1；§3.1 资源清单与 SHA256/CRLF → 前置决策 2/3、Task 4；§3.2 模板改动 → Task 5；§3.3 两处放行 → Task 6；§3.4 明确不做 → 前置决策 1/8/16；§4 数据流 → 手工清单"未登录 200"；§5.2 三层守卫 → Task 1/2/3 + Task 7 Step 1/3/4；§六 测试计划 → 验证收口；§七 风险 1–8 → 风险点 1/2/3/4/5/10/12/14 与手工清单；§八/§九 已复核，无需实施动作。无 spec 要求遗漏。
- **Placeholder scan**：全文无占位符；机器扫描 TBD / TODO / "implement later" / "类似 Task N" 等词的唯一命中是本行自审描述本身。所有代码步骤均给出完整代码块，所有命令给出期望输出；Task 1 的 JS、Task 5 的 Node heredoc、Task 7 的 Python heredoc 三段脚本已用 `node --check` / `python -m py_compile` 实测语法通过。
- **Type consistency**：4 个文件名与（字节数, SHA256）在「前置决策 2」「Task 1 `BASELINE`」「Task 3 `BASELINE`」「Task 7 Step 3」四处逐字一致（各出现 4 次，机器计数核实），Task 4 Step 3/5 通过命令比对同一基线；`/vendor/` 映射在 Task 5 脚本与 Task 1 断言中一致；`extractAssetRefs` / `fileNameOf` 定义与调用一致；`VendorAssetsTest.Expected` 的 `bytes()` / `sha256()` 访问器与 record 声明一致。
- **Java 未做预编译**：Task 2 的用例片段与 Task 3 的测试类需完整 reactor 依赖，本轮只做了语法目视核对；其编译与断言由 Task 2 / Task 3 的「红」命令在实施时验证，不把"看起来对"当作已验证。
- **实证补正（写计划时发现，未改已复核的 spec）**：web 模块 `-am` 必需性（不带 EXIT=1 / 带 EXIT=0）、unpkg 实际解析版本、模板 index/工作树行尾、29 个外链计数、三个 LICENSE URL 的 200/404 结果、fat jar 打包 EXIT=0，均已写入前置决策与对应步骤。spec §六 的"两条命令能跑通"一句已在实施收尾时订正为「仅 bootstrap 一条成立、web 须带 `-am`」（见 spec §六「命令前提」）。
- **执行交接**：计划保存后由用户审核；通过后按 `subagent-driven-development`（推荐，逐 Task 派新子代理 + 两阶段复核）或 `executing-plans`（本会话批量执行 + 检查点）二选一实施。

## 实施结果（2026-12-01 完成）

**状态**：Task 1–7 全部完成，7 个 commit，工作区干净，未 push。上方 31 个 Task 步骤复选框已勾；「手工离线清单」10 项**保持未勾**——它们是断网/浏览器验收项，本轮环境不具备，未实测，按「不假绿」原则留空待执行。

| Commit | Task | 内容 |
|---|---|---|
| `40fdaa5` | 1 红 | `vendor-localization.test.js` 8 用例 |
| `bf46fb0` | 2 红 | `/vendor/**` 匿名可达用例 |
| `712dc3d` | 3 红 | `VendorAssetsTest` 字节/SHA256 |
| `53d96b7` | 4a | `.gitattributes` `vendor/** -text`（独立提交，先于 vendor 文件入库） |
| `1d78b55` | 4b | 4 个 vendor 资源 + `NOTICE.txt` |
| `cfe1b43` | 5 绿 | 8 页 29 个引用 → `/vendor/*` |
| `92ce5ce` | 6 绿 | `SecurityConfig:127` + `WebMvcConfig:26` 两处放行 |

**实测验证（实施后在本机复跑）**

| 层 | 命令 | 结果 |
|---|---|---|
| 前端 | `(cd frontend-tests && node --test)` | **50/50** 通过 |
| bootstrap | `mvn -o -q -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest` | **EXIT=0**（6 用例） |
| web | `mvn -o -q -pl company-rag-web -am test -Dtest=VendorAssetsTest -Dsurefire.failIfNoSpecifiedTests=false` | **Tests run: 1, Failures: 0** |
| fat jar | `mvn -o -q -pl company-rag-bootstrap -am package -Dmaven.test.skip=true` + `BOOT-INF/lib` 嵌套解析 | **EXIT=0**，4 资源字节/SHA256 **4/4 吻合** |
| blob | `git cat-file -p :<path> \| sha256sum` | 4 个**工作树与 index 逐字节一致**，`check-attr` 返回 `text: unset` |

**未完成（如实标注）**：`curl -sI http://localhost:8080/vendor/...` HTTP 冒烟与「手工离线清单」全部 10 项未执行。原因：本机无可用运行环境，环境探测命令被安全审批拦截。**上线前必须补做**，重点是登录页 Element Plus 2.14.9 → 2.6.1 的样式与 `show-password` 行为核对。

**与计划的偏离**：无功能偏离。唯一超出计划文本的动作是按 spec §七.9 修正 `index.html:7` 的过时注释——计划风险点 15 原本要求「先改 spec 再动」，已按此顺序执行（spec 补 §七.9 → 再改注释）。
