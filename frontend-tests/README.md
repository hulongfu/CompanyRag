# frontend-tests — 前端纯判定逻辑自动化回归

覆盖 spec §7-14（审批前端行为）、文档管道状态展示、页面动作守卫、第三方资源本地化。
**零依赖**，用 Node 22 内置 `node:test`，无需 `npm install`。

```bash
cd frontend-tests && node --test          # 或 npm test
```

已接入本地推送门禁：`scripts/verify.sh` 检测到 `company-rag-web/src/main/resources/{templates,static}/`
或 `frontend-tests/` 有改动时自动执行本目录全部用例（`--full` 亦执行）；未安装 node 时只告警不阻断。

## 为什么被测代码是从模板现场抽取的

`src/pure-module.js` 用 `// ==== [FRONTEND-PURE-START] / [END]` 两个锚点，从
`company-rag-web/src/main/resources/templates/index.html` 与 `documents.html`
里切出纯判定函数，再用 `new Function` 求值。**测试目录里没有这些函数的第二份实现。**

若在测试里另抄一份，页面改坏而副本不会红 —— 那正是 G-5 要闭合的洞（§15 的 SSE
`catch` 分支修复、§20 的续跑上限下发修复，此前都没有任何自动化回归）。锚点被删或改名时
抽取器直接抛错，测试不会静默退化成空跑。

## 测试文件与覆盖范围

| 文件 | 覆盖内容 |
| --- | --- |
| `test/approval-frontend.test.js` | 审批轮询纯判定：`isStreamTerminatedNormally`（DONE/SUSPENDED 后断连不得报「网络错误」）、`resolveMaxResumeAttempts`（续跑上限以服务端下发值为准，非法值回落 3）、`decidePollTimeout`、`decidePollStep`、`decideResumeFollowUp`、锚点缺失必须抛错、内联脚本语法守卫 |
| `test/document-status-frontend.test.js` | 文档管道状态（index.html / documents.html 双页同跑）：审批拒绝/过期优先、历史文档不轮询、八态文案与终态判定、viewer 不可重跑、轮询上限 600、`/status` 必须经 `adaptStatus` 适配、`taskId` 键统一防重复轮询、双页加载器参数生效守卫 |
| `test/doc-actions-guards.test.js` | 页面动作守卫（源码级断言）：删除入口对 viewer 隐藏、删除二次确认且确认早于请求、轮询触顶必须提示并拉一次真实状态、两页上限与文案一致、「已停止跟踪」与「解析中」可区分、手动刷新入口存在、重跑后清 stale、终态不被「状态未知」掩盖、上传格式文案与白名单一致、admin 无空壳配置且统计有真实数据源 |
| `test/vendor-localization.test.js` | 第三方资源本地化：9 个模板零 `http(s)://` 外链、全部指向 `/vendor/` 且文件同名存在、4 个 vendor 文件字节数与 SHA256 等于 spec §3.1 基线 |

| `test/auth-refresh.test.js` | 认证静默续期（直接加载生产 `static/auth-client.js`）：200 不刷新、401 刷新后带新 token 重试、refresh token 轮换写回、并发单飞、刷新失败/重试仍 401/无凭证才跳登录、8 个受保护页面均已接线且无裸跳登录 |

当前共 **85 个用例**（`node --test` 实测全绿）。

## 不覆盖（必须靠真机走查）

Vue 渲染、Element Plus 表格与按钮交互、审批中心页决策提交、多会话定时器互不干扰的
真实计时行为 —— 这些依赖 DOM/浏览器，纯函数层无法证明。spec §7-14 的自动化状态因此
仍是「部分」，不得表述为完全满足。
