/**
 * 文档管道状态前端回归：两页共享同一组纯判定函数，从生产模板现场抽取求值。
 *
 * 覆盖：审批终态优先、历史文档、八态映射、重跑可见性、轮询上限、
 * /status → 标准 VO 适配、语法守卫、双页加载器参数生效守卫。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

import {
    loadPureFunctions, extractPureBlock, extractInlineScripts,
    INDEX_HTML_PATH, DOCUMENTS_HTML_PATH, DOC_STATUS_EXPORTED,
} from '../src/pure-module.js';

const indexHtml = readFileSync(INDEX_HTML_PATH, 'utf8');
const documentsHtml = readFileSync(DOCUMENTS_HTML_PATH, 'utf8');
const PAGES = [
    ['index.html', indexHtml],
    ['documents.html', documentsHtml],
];

for (const [name, html] of PAGES) {
    const fns = loadPureFunctions(html, DOC_STATUS_EXPORTED);

    test(`${name}: 审批拒绝/过期优先于 pipelineStatus`, () => {
        for (const publishStatus of ['REJECTED', 'EXPIRED']) {
            const r = fns.combineStatus({ publishStatus, pipelineStatus: 'PENDING_APPROVAL' });
            assert.equal(r.text, publishStatus === 'REJECTED' ? '已拒绝' : '已过期');
            assert.equal(r.poll, false);
            assert.equal(r.terminal, true);
        }
    });

    test(`${name}: 无 state 历史文档不轮询不重跑`, () => {
        const r = fns.combineStatus({ pipelineStatus: null, taskId: null });
        assert.match(r.text, /历史记录/);
        assert.equal(r.poll, false);
        assert.equal(r.retry, false);
    });

    test(`${name}: 八态文案与终态/轮询判定`, () => {
        const expected = {
            PENDING: '排队中', PARSING: '解析中', CHUNKING: '切分中', RAG_INGEST: '入库中',
            PENDING_APPROVAL: '待审批', VECTORIZING: '向量化中', SUCCESS: '已完成', FAILED: '失败',
        };
        for (const [status, text] of Object.entries(expected)) {
            const r = fns.combineStatus({ pipelineStatus: status, taskId: 'task-1' });
            assert.equal(r.text, text, `状态 ${status} 文案`);
            const terminal = status === 'SUCCESS' || status === 'FAILED';
            assert.equal(r.terminal, terminal, `状态 ${status} terminal`);
            assert.equal(r.poll, !terminal && status !== 'PENDING_APPROVAL', `状态 ${status} poll`);
        }
    });

    test(`${name}: viewer 不可重跑，大小写不敏感`, () => {
        const failed = { pipelineStatus: 'FAILED', taskId: 'x' };
        assert.equal(fns.canRetry(failed, 'viewer'), false);
        assert.equal(fns.canRetry(failed, 'VIEWER'), false);
        assert.equal(fns.canRetry(failed, 'admin'), true);
        assert.equal(fns.canRetry({ pipelineStatus: 'FAILED', taskId: null }, 'admin'), false);
    });

    test(`${name}: 轮询上限为 600 次（3s × 600 ≈ 30 分钟）`, () => {
        // 上限只用于兜底：5 分钟对大文档（解析+切分+向量化）明显不够，
        // 触顶后的提示与「状态未知」标识由 doc-actions-guards.test.js 覆盖。
        assert.equal(fns.DOC_POLL_MAX_ATTEMPTS, 600);
    });

    test(`${name}: /status 响应必须经 adaptStatus 适配`, () => {
        const adapted = fns.adaptStatus(
            { status: 'PARSING', step: 'ParseStep', errorMsg: null }, 'task-1');
        assert.equal(adapted.pipelineStatus, 'PARSING');
        assert.equal(adapted.taskId, 'task-1');
        assert.equal(adapted.status, undefined, '不得把 ETL 粗粒度 status 混入适配结果');
        const r = fns.combineStatus(adapted);
        assert.equal(r.text, '解析中');
        assert.equal(r.poll, true);

        const failed = fns.adaptStatus({ status: 'FAILED', errorStep: 'VECTORIZE' }, 't2');
        assert.equal(fns.combineStatus(failed).retry, true);

        assert.match(fns.combineStatus(fns.adaptStatus(null, 't3')).text, /历史记录/);
    });

    test(`${name}: 全部内联脚本语法可解析`, () => {
        const scripts = extractInlineScripts(html);
        assert.ok(scripts.length > 0, '不应为空（传 HTML 文本而非路径）');
        scripts.forEach((code, i) => {
            assert.ok(code.trim().length > 0, `第 ${i + 1} 段为空`);
            assert.doesNotThrow(() => new vm.Script(code), `第 ${i + 1} 段语法错误`);
        });
    });
}

test('轮询集键统一用 taskId（防 uid/taskId 混用导致同一任务重复轮询）', () => {
    // activeTasks 的键必须统一为 String(taskId)；onUploadSuccess 与 loadDocuments 入集键不一致
    // 会让同一任务被轮询两遍。语法守卫查不到这类运行时错误，故做源码级断言。
    assert.doesNotMatch(indexHtml, /activeTasks\.value\s*=\s*new Map\(activeTasks\.value\)\.set\(uploadFile\.uid/);
    assert.doesNotMatch(documentsHtml, /activeTasks\.value\s*=\s*new Map\(activeTasks\.value\)\.set\(uploadFile\.uid/);
    // tickPoll 循环体不得残留已重命名的循环变量
    const pollBody = indexHtml.slice(indexHtml.indexOf('async function tickPoll'), indexHtml.indexOf('async function retryTask'));
    assert.doesNotMatch(pollBody, /\buid\b/, 'tickPoll 内不得残留 uid（循环键已改为 taskId）');
});

test('双页加载器参数必须生效（防传参遗漏导致假绿）', () => {
    const i = loadPureFunctions(indexHtml, DOC_STATUS_EXPORTED);
    const d = loadPureFunctions(documentsHtml, DOC_STATUS_EXPORTED);
    assert.equal(i.DOC_STATUS_PAGE_TAG, 'index');
    assert.equal(d.DOC_STATUS_PAGE_TAG, 'documents');
    assert.notEqual(extractPureBlock(indexHtml), extractPureBlock(documentsHtml));
});
