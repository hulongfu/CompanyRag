/**
 * 文档操作前端护栏回归。
 *
 * 覆盖四类「有 UI 但没效果 / 有操作但没护栏」的缺陷：
 *   1. 删除必须有二次确认，且 viewer 不得看到删除入口（两页口径必须一致）；
 *   2. 轮询达到上限时不得静默放弃：必须提示 + 立即拉一次真实状态 + 行内标「状态未知」；
 *   3. 上传文案声明的格式集合必须与 beforeUpload 白名单完全一致（防文案漂移）；
 *   4. 「切分策略」这类未接后端的假控件不得回归。
 *
 * 断言一律读生产模板本体（与 document-status-frontend.test.js 同一原则），
 * 避免测副本导致页面改坏而测试仍绿。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { dirname, join } from 'node:path';

import {
    loadPureFunctions, extractInlineScripts,
    INDEX_HTML_PATH, DOCUMENTS_HTML_PATH, DOC_STATUS_EXPORTED,
} from '../src/pure-module.js';

const ADMIN_HTML_PATH = join(dirname(DOCUMENTS_HTML_PATH), 'admin.html');

const indexHtml = readFileSync(INDEX_HTML_PATH, 'utf8');
const documentsHtml = readFileSync(DOCUMENTS_HTML_PATH, 'utf8');
const adminHtml = readFileSync(ADMIN_HTML_PATH, 'utf8');

/** 取函数体文本：从签名处切到下一个同级函数声明之前，避免误取全页。 */
function bodyAfter(html, signature, nextSignature) {
    const start = html.indexOf(signature);
    assert.ok(start >= 0, `页面缺少 ${signature}`);
    const end = nextSignature ? html.indexOf(nextSignature, start) : -1;
    return html.slice(start, end > start ? end : start + 3000);
}

const DELETE_ENTRIES = [
    ['index.html', indexHtml, 'async function deleteDocument', 'function submitApproval'],
    ['documents.html', documentsHtml, 'async function deleteDoc', 'function goBack'],
];

const POLL_ENTRIES = [
    ['index.html', indexHtml, 'async function tickPoll', 'async function retryTask'],
    ['documents.html', documentsHtml, 'async function tickPoll', 'async function retryTask'],
];

// ---------- 1. 删除护栏 ----------

/** 压平空白后按标签级正则断言，避免属性换行导致「找不到 v-if」的假红/假绿。 */
function compact(html) {
    return html.replace(/\s+/g, ' ');
}

test('documents.html 的删除按钮必须对 viewer 隐藏（与 index.html 口径一致）', () => {
    assert.match(compact(documentsHtml), /v-if="role !== 'viewer'"[^>]*@click="deleteDoc\(/,
        '删除按钮缺少 role 守卫：viewer 会看到自己无权使用的按钮，点击后端返回 403');
});

test('index.html 的删除入口必须对 viewer 隐藏（回归保护）', () => {
    assert.match(compact(indexHtml), /v-if="role !== 'viewer'"[^>]*@click\.stop="deleteDocument\(/,
        '聊天页删除入口缺少 role 守卫');
});

// ---------- 1.1 生效失败可删除提示（后端已放开终态放行，两页必须同口径） ----------

test('两页「生效失败可删除」提示必须逐字一致，且不得回退成旧的禁删文案', () => {
    // [^>]*? 把匹配限制在同一个标签内：否则 title 会跨到后面别的元素上，取到不相干的提示
    const RE = /v-if="[^"]*publishStatus === 'PUBLISHING'[^"]*"[^>]*?title="([^"]*)"/;
    const pick = (name, html) => {
        const text = compact(html);
        const hits = text.match(new RegExp(RE.source, 'g')) || [];
        assert.equal(hits.length, 1, `${name}: PUBLISHING 提示锚点必须唯一，否则断言可能匹配到别的 span`);
        const m = text.match(RE);
        assert.ok(m, `${name}: 缺少 PUBLISHING 生效失败提示`);
        return m[1];
    };
    const i = pick('index.html', indexHtml);
    const d = pick('documents.html', documentsHtml);
    // 两页 v-if 写法本就不同（index 多一个恒真的 combineStatus(doc).terminal），故只断言文案相等
    assert.equal(i, d, '两页提示文案不一致：用户会以为两页行为不同');
    assert.doesNotMatch(i, /暂不能删除/, '仍是旧的禁删文案：后端已放开「管道终态 FAILED」放行');
    assert.match(i, /生效失败/);
    assert.match(i, /可直接删除/);
});

for (const [name, html, signature, next] of DELETE_ENTRIES) {
    test(`${name}: 删除必须二次确认，且确认早于 DELETE 请求`, () => {
        const body = bodyAfter(html, signature, next);
        const idxConfirm = body.indexOf('ElMessageBox.confirm');
        const idxRequest = body.indexOf("method: 'DELETE'");
        assert.ok(idxConfirm >= 0, '删除未二次确认：误点即永久删除，无挽回入口');
        assert.ok(idxRequest >= 0, '未找到 DELETE 请求，断言可能已失效');
        assert.ok(idxConfirm < idxRequest, '必须先确认再发请求，否则确认框只是摆设');
        assert.match(body, /cancelButtonText/, '确认框需给出取消语义文案');
    });
}

for (const [name, html, signature, next] of DELETE_ENTRIES) {
    test(`${name}: 取消确认不得继续发请求`, () => {
        const body = bodyAfter(html, signature, next);
        // confirm 必须在 try 内，catch 里必须直接 return；否则取消会抛未捕获 rejection。
        // catch 允许省略绑定参数（`catch {`），两页既有写法不同，都要认。
        assert.match(body, /try\s*\{[\s\S]*ElMessageBox\.confirm[\s\S]*\}\s*catch\s*(?:\([^)]*\))?\s*\{[\s\S]{0,300}?return/,
            '取消路径必须在 catch 中静默 return');
    });
}

// ---------- 2. 轮询放弃 ----------

for (const [name, html, signature, next] of POLL_ENTRIES) {
    test(`${name}: 轮询达到上限必须提示并立即拉一次真实状态`, () => {
        const body = bodyAfter(html, signature, next);
        assert.match(body, /DOC_POLL_GIVE_UP_TEXT/, '上限分支必须给出可见提示，不得静默放弃');
        assert.match(body, /pollExceeded\(/, '上限判定必须走共享纯函数，避免两页口径漂移');
        assert.match(body, /loadDocs\(\)|loadDocuments\(\)/,
            '放弃轮询后必须立即刷新列表，否则行内状态停留在旧值');
    });
}

test('两页轮询上限与放弃文案必须一致（单侧改动会让人误以为行为不同）', () => {
    const i = loadPureFunctions(indexHtml, DOC_STATUS_EXPORTED);
    const d = loadPureFunctions(documentsHtml, DOC_STATUS_EXPORTED);
    assert.equal(i.DOC_POLL_MAX_ATTEMPTS, d.DOC_POLL_MAX_ATTEMPTS);
    // 3s 一次、上限 600 ≈ 30 分钟：大文档解析+切分+向量化常超过 5 分钟
    assert.ok(i.DOC_POLL_MAX_ATTEMPTS >= 600,
        `轮询上限 ${i.DOC_POLL_MAX_ATTEMPTS} 偏小，大文档会在处理中被前端放弃`);
    assert.ok(typeof i.DOC_POLL_GIVE_UP_TEXT === 'string' && i.DOC_POLL_GIVE_UP_TEXT.trim().length > 0);
    assert.equal(i.DOC_POLL_GIVE_UP_TEXT, d.DOC_POLL_GIVE_UP_TEXT);
    // 提示必须说清「已停止自动刷新 + 需要手动刷新」，只说「未更新」会让人继续干等
    assert.match(i.DOC_POLL_GIVE_UP_TEXT, /停止/);
    assert.match(i.DOC_POLL_GIVE_UP_TEXT, /刷新/);
});

test('pollExceeded 边界：未达上限不放弃，达到即放弃', () => {
    for (const [, html] of [['index.html', indexHtml], ['documents.html', documentsHtml]]) {
        const fns = loadPureFunctions(html, DOC_STATUS_EXPORTED);
        const max = fns.DOC_POLL_MAX_ATTEMPTS;
        assert.equal(fns.pollExceeded(max - 1), false);
        assert.equal(fns.pollExceeded(max), true);
        assert.equal(fns.pollExceeded(max + 1), true);
        assert.equal(fns.pollExceeded(0), false);
    }
});

for (const [name, html] of [['index.html', indexHtml], ['documents.html', documentsHtml]]) {
    test(`${name}: 状态列必须能把「已停止跟踪」与「解析中」区分开`, () => {
        assert.match(html, /isStale\(/, '缺少 isStale 判定，放弃轮询后行内仍显示「解析中」');
        assert.match(html, /状态未知/, '缺少「状态未知」文案');
        const fns = loadPureFunctions(html, DOC_STATUS_EXPORTED);
        assert.equal(fns.isStale('t1', new Set(['t1'])), true);
        assert.equal(fns.isStale('t1', new Set()), false);
        assert.equal(fns.isStale(null, new Set(['t1'])), false, '无 taskId 的历史文档不得被标成状态未知');
        assert.equal(fns.isStale(123, new Set(['123'])), true, 'taskId 可能是非字符串，需按 String 归一');
    });
}

// ---------- 2.1 重跑闭环：触顶放弃后重跑必须能重新跟踪 ----------

const RETRY_ENTRIES = [
    ['index.html', indexHtml, 'async function retryTask', 'function onVisibilityChange'],
    ['documents.html', documentsHtml, 'async function retryTask', 'function onVisibilityChange'],
];

for (const [name, html, signature, next] of RETRY_ENTRIES) {
    test(`${name}: 重跑成功后必须清除「状态未知」标记`, () => {
        const body = bodyAfter(html, signature, next);
        // 触顶会 markStale；重跑若不清，loadDocuments 里 isStale 会跳过该任务，
        // 既不重新入轮询、行内也永远显示「状态未知」——补跑闭环断裂
        assert.match(body, /clearStale\(doc\.taskId\)/,
            '重跑成功未清 stale：任务不会重新进入轮询，状态永久停在「状态未知」');
    });
}

// ---------- 2.2 终态优先于「状态未知」 ----------

const LIST_ENTRIES = [
    ['index.html', indexHtml, 'async function loadDocuments', 'function refreshDocuments'],
    ['documents.html', documentsHtml, 'async function loadDocs', 'function refreshDocs'],
];

for (const [name, html, signature, next] of LIST_ENTRIES) {
    test(`${name}: 已终态文档必须清除「状态未知」，不得掩盖真实结果`, () => {
        const body = bodyAfter(html, signature, next);
        // 触顶后任务若已 FAILED/SUCCESS，isStale 分支会优先渲染「状态未知」，
        // 把成功结果与失败原因一起藏起来。拉列表时对非轮询态文档必须清 stale。
        assert.match(body, /!combineStatus\(doc\)\.poll[\s\S]{0,160}clearStale\(/,
            '终态文档未清 stale：「状态未知」会覆盖真实的成功/失败结果');
    });
}

test('documents.html 必须有手动刷新入口（放弃轮询后用户才有自救手段）', () => {
    assert.match(documentsHtml, /@click="refreshDocs"/, '页面缺少刷新按钮');
    // 主动刷新必须清掉 stale 标记，否则用户点了刷新也回不到自动跟踪
    assert.match(documentsHtml, /function refreshDocs\(\)\s*\{[\s\S]*?staleTaskIds\.value = new Set\(\)/);
    assert.match(indexHtml, /function refreshDocuments\(\)\s*\{[\s\S]*?staleTaskIds\.value = new Set\(\)/);
});

// ---------- 3. 上传文案与白名单 ----------

test('上传文案声明的格式集合必须等于 beforeUpload 白名单', () => {
    const tipMatch = indexHtml.match(/支持\s*([^，]*?)\s*，\s*单文件最大/);
    assert.ok(tipMatch, '未找到上传格式文案');
    const tipFormats = tipMatch[1]
        .split('/')
        .map((s) => s.trim().toUpperCase())
        .filter(Boolean);

    const allowedMatch = indexHtml.match(/const allowed = \[([^\]]*)\]/);
    assert.ok(allowedMatch, '未找到 beforeUpload 白名单');
    const allowedFormats = allowedMatch[1]
        .split(',')
        .map((s) => s.trim().replace(/['"]/g, '').toUpperCase())
        .filter(Boolean);

    assert.deepEqual(
        [...new Set(tipFormats)].sort(),
        [...new Set(allowedFormats)].sort(),
        `文案声明 ${tipFormats.join('/')} 与白名单 ${allowedFormats.join('/')} 不一致：用户会按文案预期却被拦，或反之`);
});

// ---------- 4. 假 UI 不得回归 ----------

test('index.html 不得残留未接后端的切分策略控件', () => {
    // 曾存在 v-model="splitStrategy" 的下拉框，但没有 :data 传给 el-upload，
    // 后端 upload() 也不接收该参数，用户选了也不生效——有 UI 但无效比没有更误导。
    assert.doesNotMatch(indexHtml, /splitStrategy/, '切分策略选择器未经后端接通，不得放回页面');
    assert.doesNotMatch(indexHtml, /strategy-select/);
});

test('admin.html 不得残留空壳配置（保存按钮不发请求却提示成功）', () => {
    assert.doesNotMatch(adminHtml, /splitStrategy/, '默认切分策略未接后端，不得作为可配置项展示');
    assert.doesNotMatch(adminHtml, /配置已保存/, '不得保留「假成功」提示');
});

test('documents.html 的用户提示必须统一走 Element Plus，不得用原生 alert', () => {
    // 原生 alert 阻塞渲染线程，且与同页送审/下架/删除的 ElMessage 风格割裂
    assert.doesNotMatch(documentsHtml, /window\.alert\(|\balert\(/,
        '页面仍有原生 alert：重跑失败等提示应使用 ElementPlus.ElMessage');
    assert.match(documentsHtml, /ElMessage\.error\('重跑失败：'/,
        '重跑失败提示必须改用 ElMessage.error');
});

test('admin.html 统计必须来自真实接口，不得写死演示数字', () => {
    // 与假配置同类：写死的 12/256/1080/3 会让管理员把演示数据当成线上实况。
    assert.doesNotMatch(adminHtml, /documents:\s*12\b/, '文档总数仍是写死的演示值');
    assert.doesNotMatch(adminHtml, /queries:\s*1080\b/, '查询次数仍是写死的演示值');
    assert.match(adminHtml, /\/api\/document\/list/, '统计未接真实接口');
});

// ---------- 5. 文档列表分页与筛选 ----------

test('documents.html 必须走服务端分页接口并提供搜索/筛选/分页控件', () => {
    assert.match(documentsHtml, /\/api\/document\/page\?/, '文档管理页未使用分页接口');
    assert.match(documentsHtml, /v-model="filters\.keyword"/, '缺少文件名搜索框');
    assert.match(documentsHtml, /v-model="filters\.pipelineStatus"/, '缺少处理状态筛选');
    assert.match(documentsHtml, /v-model="filters\.publishStatus"/, '缺少发布状态筛选');
    assert.match(documentsHtml, /<el-pagination/, '缺少分页控件');
    assert.match(documentsHtml, /params\.append\('keyword'/, '筛选条件未传给后端');
});

test('index 侧栏可搜索且限制渲染条数，但不得改变全量 documents（轮询依赖）', () => {
    assert.match(indexHtml, /v-model="docSearch"/, '侧栏缺少文件名搜索');
    assert.match(indexHtml, /v-for="doc in visibleDocuments"/, '侧栏仍全量平铺');
    // 展示层只做过滤 + 截断，不得回写 documents，否则后台非当前页任务会丢失轮询
    const body = bodyAfter(indexHtml, 'const visibleDocuments = computed', 'const selectedDocId');
    assert.match(body, /slice\(0,\s*20\)/, '侧栏渲染未设上限');
    assert.doesNotMatch(body, /documents\.value\s*=/, '侧栏展示层不得覆盖全量 documents');
});

// ---------- 6. 语法守卫 ----------

for (const [name, html] of [['index.html', indexHtml], ['documents.html', documentsHtml], ['admin.html', adminHtml]]) {
    test(`${name}: 全部内联脚本语法可解析`, () => {
        const scripts = extractInlineScripts(html);
        assert.ok(scripts.length > 0, '不应为空（传 HTML 文本而非路径）');
        scripts.forEach((code, i) => {
            assert.ok(code.trim().length > 0, `第 ${i + 1} 段为空`);
            assert.doesNotThrow(() => new vm.Script(code), `第 ${i + 1} 段语法错误`);
        });
    });
}
