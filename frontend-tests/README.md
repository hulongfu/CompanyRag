# frontend-tests — 前端纯判定逻辑自动化回归

覆盖 spec §7-14（审批前端行为）。**零依赖**，用 Node 22 内置 `node:test`，无需 `npm install`。

```bash
cd frontend-tests && node --test          # 或 npm test
```

## 为什么被测代码是从 index.html 现场抽取的

`src/pure-module.js` 用 `// ==== [FRONTEND-PURE-START] / [END]` 两个锚点从
`company-rag-web/src/main/resources/templates/index.html` 里切出纯判定函数，
再用 `new Function` 求值。**测试目录里没有这些函数的第二份实现。**

若在测试里另抄一份，页面改坏而副本不会红 —— 那正是 G-5 要闭合的洞（§15 的 SSE
`catch` 分支修复、§20 的续跑上限下发修复，此前都没有任何自动化回归）。锚点被删或改名时
抽取器直接抛错，测试不会静默退化成空跑。

## 覆盖范围

| 被测函数 | 对应检查点 |
| --- | --- |
| `isStreamTerminatedNormally` | §15：DONE / SUSPENDED 后连接异常关闭不得报「网络错误」 |
| `resolveMaxResumeAttempts` | §20：续跑上限以服务端下发值为准，非法值回落 3 |
| `decidePollTimeout` | 10 分钟轮询超时 |
| `decidePollStep` | 上限耗尽 / RUNNING / DONE / 未齐备 / 齐备转续跑 |
| `decideResumeFollowUp` | §7-14：不误报中断、再挂起继续轮询、不叠加第二条错误 |
| 语法守卫 | 重构后 index.html 全部内联脚本仍能被 `vm.Script` 解析 |

## 不覆盖（必须靠真机走查）

Vue 渲染、Element Plus 表格与按钮交互、审批中心页决策提交、多会话定时器互不干扰的
真实计时行为 —— 这些依赖 DOM/浏览器，纯函数层无法证明。spec §7-14 的自动化状态因此
仍是「部分」，不得表述为完全满足。
