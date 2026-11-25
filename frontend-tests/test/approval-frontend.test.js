/**
 * §7-14 前端审批行为自动化回归（G-5）。
 *
 * 被测代码不是副本：全部由 pure-module.js 从生产页面 index.html 现场抽取求值，
 * 页面里改坏了这里就会红。覆盖 §7-14 六个检查点里可用纯函数判定的部分。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';

import { loadPureFunctions, extractPureBlock, extractInlineScripts, INDEX_HTML_PATH } from '../src/pure-module.js';

const {
    FALLBACK_MAX_RESUME_ATTEMPTS,
    isStreamTerminatedNormally,
    resolveMaxResumeAttempts,
    decidePollTimeout,
    decidePollStep,
    decideResumeFollowUp,
} = loadPureFunctions();

// ========== 抽取器自身：防止锚点被删导致测试静默空跑 ==========

test('语法守卫：index.html 全部内联脚本必须能被解析（重构后页面不得语法损坏）', async () => {
    const vm = (await import('node:vm')).default;
    const scripts = extractInlineScripts();
    assert.ok(scripts.length >= 2, `应至少解析到 2 段内联脚本，实际 ${scripts.length}`);
    scripts.forEach((code, i) => {
        assert.ok(code.trim().length > 0, `第 ${i + 1} 段内联脚本为空`);
        assert.doesNotThrow(() => new vm.Script(code),
            `第 ${i + 1} 段内联脚本存在语法错误`);
    });
});

test('锚点缺失时抽取器必须抛错，不允许静默返回空块', () => {
    assert.throws(() => extractPureBlock('<html>没有锚点</html>'), /起始锚点/);
    assert.throws(() => extractPureBlock('// ==== [FRONTEND-PURE-START] 只有头'), /结束锚点/);
    assert.throws(() => extractPureBlock('// ==== [FRONTEND-PURE-END]\n// ==== [FRONTEND-PURE-START]'),
        /顺序颠倒/);
});

test('生产页面确实存在且抽取块非空', () => {
    const block = extractPureBlock();
    assert.ok(block.includes('function decidePollStep'), '抽取块应包含 decidePollStep 本体');
    assert.ok(INDEX_HTML_PATH.endsWith('index.html'));
});

// ========== §15 修复：SSE 断连不得误报「网络错误」 ==========

test('正常收尾判定：DONE 后断连属正常，不得抛成网络错误', () => {
    assert.equal(isStreamTerminatedNormally(true, false), true);
});

test('正常收尾判定：SUSPENDED 后断连同样属正常（挂起轮服务端立即 complete）', () => {
    assert.equal(isStreamTerminatedNormally(false, true), true);
});

test('正常收尾判定：两者都没收到才是真中断，必须抛', () => {
    assert.equal(isStreamTerminatedNormally(false, false), false);
});

test('正常收尾判定：字段缺失（undefined）不得当成已收尾', () => {
    assert.equal(isStreamTerminatedNormally(undefined, undefined), false);
});

// ========== §20 修复：续跑上限以服务端下发值为准 ==========

test('上限取值：服务端下发值优先于本地兜底常量', () => {
    assert.equal(resolveMaxResumeAttempts({ maxResumeAttempts: 5 }), 5);
    assert.equal(resolveMaxResumeAttempts({ maxResumeAttempts: 1 }), 1);
});

test('上限取值：老后端未下发时回落本地兜底常量 3', () => {
    assert.equal(FALLBACK_MAX_RESUME_ATTEMPTS, 3);
    assert.equal(resolveMaxResumeAttempts({}), 3);
    assert.equal(resolveMaxResumeAttempts({ maxResumeAttempts: undefined }), 3);
    assert.equal(resolveMaxResumeAttempts(null), 3);
});

test('上限取值：非法值（0 / 负数 / 字符串 / NaN）一律回落，不得让比较退化成永假', () => {
    for (const bad of [0, -1, '3', NaN, Infinity, {}, null, true]) {
        assert.equal(resolveMaxResumeAttempts({ maxResumeAttempts: bad }), 3,
            `非法值 ${String(bad)} 应回落 3`);
    }
});

// ========== 轮询超时 ==========

test('轮询超时：未到 deadline 不动作，deadline 当刻仍不算超时', () => {
    assert.equal(decidePollTimeout(1000, 2000), null);
    assert.equal(decidePollTimeout(2000, 2000), null);
});

test('轮询超时：超过 deadline 停轮询并给出超时文案', () => {
    const r = decidePollTimeout(2001, 2000);
    assert.equal(r.action, 'stop');
    assert.equal(r.error, '审批已超时，请重新提问');
    assert.equal(r.hint, '');
});

// ========== 单轮决策判定 ==========

test('决策判定：响应为空时保持轮询，不得报错', () => {
    assert.deepEqual(decidePollStep(null), { action: 'continue' });
    assert.deepEqual(decidePollStep(undefined), { action: 'continue' });
});

test('决策判定：续跑次数达上限立即停并带出次数', () => {
    const r = decidePollStep({ resumeAttempts: 3, maxResumeAttempts: 3 });
    assert.equal(r.action, 'stop');
    assert.equal(r.error, '续跑多次失败（已尝试 3 次），请联系管理员');
    assert.equal(r.hint, '');
});

test('决策判定：上限按服务端下发值算，本地常量 3 不得抢跑（§20 判别力用例）', () => {
    const r = decidePollStep({ resumeAttempts: 4, maxResumeAttempts: 5, resumeReady: true });
    assert.equal(r.action, 'resume', '服务端上限 5 时第 4 次不该被判耗尽');
});

test('决策判定：RUNNING 继续轮询并提示执行中', () => {
    assert.deepEqual(decidePollStep({ resumeState: 'RUNNING' }),
        { action: 'continue', hint: '正在继续执行…' });
});

test('决策判定：DONE 停轮询且清空提示，不得触发续跑', () => {
    assert.deepEqual(decidePollStep({ resumeState: 'DONE' }), { action: 'stop', hint: '' });
});

test('决策判定：决策未齐备继续等待，且不得改写提示文案', () => {
    assert.deepEqual(decidePollStep({ resumeReady: false }), { action: 'continue' });
    assert.deepEqual(decidePollStep({}), { action: 'continue' });
});

test('决策判定：决策齐备转 resume 并给出续跑提示', () => {
    assert.deepEqual(decidePollStep({ resumeReady: true }),
        { action: 'resume', hint: '审批已完成，正在继续执行…' });
});

// ========== 续跑收尾（§7-14「不误报中断」+「再挂起继续轮询」） ==========

test('续跑收尾：续跑失败带出原因', () => {
    assert.deepEqual(decideResumeFollowUp({ ok: false, error: '续跑失败：HTTP 500' }, false),
        { error: '续跑失败：HTTP 500' });
});

test('续跑收尾：缺 error 字段时用兜底文案，不得显示 undefined', () => {
    assert.deepEqual(decideResumeFollowUp({ ok: false }, false),
        { error: '续跑失败，请稍后重试' });
});

test('续跑收尾：DONE 与 SUSPENDED 都没收到才报中断', () => {
    assert.deepEqual(decideResumeFollowUp({ ok: true, sawDone: false, sawSuspended: false }, false),
        { error: '续跑中断，未生成完整结果，请重试' });
});

test('续跑收尾：已挂起不得报中断，必须转继续轮询（graph 会再落一批单）', () => {
    assert.deepEqual(
        decideResumeFollowUp({ ok: true, sawDone: false, sawSuspended: true }, false),
        { rePoll: true });
});

test('续跑收尾：正常完成走刷新行号', () => {
    assert.deepEqual(
        decideResumeFollowUp({ ok: true, sawDone: true, sawSuspended: false }, false),
        { refresh: true });
});

test('续跑收尾：消息已带错误时不得叠加第二条错误', () => {
    assert.deepEqual(
        decideResumeFollowUp({ ok: true, sawDone: false, sawSuspended: false }, true), {});
    assert.deepEqual(decideResumeFollowUp({ ok: true, sawDone: true }, true), {});
});

test('续跑收尾：outcome 为空不得抛异常', () => {
    assert.deepEqual(decideResumeFollowUp(null, false), { error: '续跑失败，请稍后重试' });
});
