/**
 * 从生产页面 index.html 里抽取「审批轮询纯判定函数」并求值。
 *
 * 为什么不在测试目录里另写一份函数：那样测的是副本，页面改了副本不会红，
 * G-5 要闭合的正是「前端修复无自动化回归」。因此这里强制读生产源码本体。
 */
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const HERE = dirname(fileURLToPath(import.meta.url));
export const INDEX_HTML_PATH = join(
    HERE, '..', '..', 'company-rag-web', 'src', 'main', 'resources', 'templates', 'index.html');
export const DOCUMENTS_HTML_PATH = join(
    HERE, '..', '..', 'company-rag-web', 'src', 'main', 'resources', 'templates', 'documents.html');

/** 文档状态纯函数导出名（两页锚点块必须导出同一组） */
export const DOC_STATUS_EXPORTED = [
    'DOC_STATUS_PAGE_TAG',
    'DOC_POLL_MAX_ATTEMPTS',
    'DOC_POLL_GIVE_UP_TEXT',
    'pollExceeded',
    'isStale',
    'adaptStatus',
    'combineStatus',
    'isTerminal',
    'statusText',
    'statusTagType',
    'canRetry',
];

const START_ANCHOR = '// ==== [FRONTEND-PURE-START]';
const END_ANCHOR = '// ==== [FRONTEND-PURE-END]';

const EXPORTED = [
    'FALLBACK_MAX_RESUME_ATTEMPTS',
    'isStreamTerminatedNormally',
    'resolveMaxResumeAttempts',
    'decidePollTimeout',
    'decidePollStep',
    'decideResumeFollowUp',
];

/** 抽取锚点之间的源码文本；锚点缺失或被改动一律抛错，避免测试静默变成空跑。 */
export function extractPureBlock(html = readFileSync(INDEX_HTML_PATH, 'utf8')) {
    const start = html.indexOf(START_ANCHOR);
    const end = html.indexOf(END_ANCHOR);
    if (start < 0) {
        throw new Error(`页面缺少起始锚点 ${START_ANCHOR}，前端纯判定函数测试已失效`);
    }
    if (end < 0) {
        throw new Error(`页面缺少结束锚点 ${END_ANCHOR}，前端纯判定函数测试已失效`);
    }
    if (end <= start) {
        throw new Error('页面的前端纯判定函数锚点顺序颠倒');
    }
    const block = html.slice(start, end);
    if (block.trim().length === 0) {
        throw new Error('页面的前端纯判定函数块为空');
    }
    return block;
}

/**
 * 抽取页面里所有内联 <script> 的源码，供语法解析守卫使用。
 * 纯判定函数是从这个页面里搬出来的，必须有一道守卫保证「搬完页面仍能解析」。
 */
export function extractInlineScripts(html = readFileSync(INDEX_HTML_PATH, 'utf8')) {
    const scripts = [];
    const re = /<script\b([^>]*)>([\s\S]*?)<\/script>/gi;
    let m;
    while ((m = re.exec(html)) !== null) {
        if (/\bsrc\s*=/i.test(m[1])) continue;
        if (/\btype\s*=\s*["']?(text\/x-)?template/i.test(m[1])) continue;
        scripts.push(m[2]);
    }
    return scripts;
}

/** 求值并返回被测函数集合；任一导出名丢失即抛错（防止改名导致断言打空）。 */
export function loadPureFunctions(html = readFileSync(INDEX_HTML_PATH, 'utf8'), exportedNames = EXPORTED) {
    // 必须把 html 传给 extractPureBlock，否则两页断言实际都读 index.html（假绿）
    const block = extractPureBlock(html);
    const factory = new Function(`${block}
return {${exportedNames.join(', ')}};`);
    const loaded = factory();
    for (const name of exportedNames) {
        if (!(name in loaded)) {
            throw new Error(`页面的前端纯判定块未导出 ${name}`);
        }
    }
    return loaded;
}
