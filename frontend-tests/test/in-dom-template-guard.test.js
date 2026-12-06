/**
 * in-DOM 模板自闭合标签守卫。
 *
 * index.html 的 Vue 模板写在 HTML 里，由浏览器 HTML 解析器解析。自定义元素
 * （el-table-column / el-input / el-transfer 等）不是 void 元素，`<el-xxx ... />`
 * 会被解析成**只有开标签**，后续兄弟节点全部被嵌进该元素内部。实测两起后果：
 *   ① 审批分组表格「分组名称」列整列渲染为空、表头挤成一团；
 *   ② el-transfer 的默认插槽（逐个渲染每个成员条目）被塞进下一行的提示 div，
 *      导致「可选 / 组内成员」两栏里每个用户都显示成「清空成员会被后端拒绝…」。
 * 这类错误 JS 语法检查和 Vue 编译都发现不了（模板本身合法），只能在源码层面锁死。
 *
 * 注意：这里的正则一律用线性写法（单一字符类），不得出现嵌套量词，
 * 否则在 1700 行的页面上会退化成指数级回溯、把测试进程挂死。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

import { INDEX_HTML_PATH } from '../src/pure-module.js';

const html = readFileSync(INDEX_HTML_PATH, 'utf8');

function selfClosingCustomElements(source) {
    const offenders = [];
    for (const match of source.matchAll(/<(el-[a-z0-9-]+)\b[^>]*\/>/g)) {
        offenders.push(`第 ${source.slice(0, match.index).split('\n').length} 行 <${match[1]}>`);
    }
    return offenders;
}

test('index.html 不得出现自闭合的自定义元素（in-DOM 模板会吞掉后续兄弟节点）', () => {
    assert.deepEqual(selfClosingCustomElements(html), [],
        'in-DOM 模板里自闭合不合法：浏览器把它当开标签，后续兄弟会被嵌进该元素内部');
});

test('守卫本身有效：自闭合写法必须被检出（防止正则失效导致静默空跑）', () => {
    assert.deepEqual(
        selfClosingCustomElements('<el-table-column prop="name" label="分组名称" />'),
        ['第 1 行 <el-table-column>']);
    // 自闭合的原生 void 元素（br/img）不受影响
    assert.deepEqual(selfClosingCustomElements('<br/><img src="a.png"/>'), []);
});

test('审批分组表格保留「分组名称」列（回归锁定：该列曾整列渲染为空）', () => {
    assert.ok(/<el-table-column prop="name" label="分组名称">/.test(html),
        '审批分组表格必须有显式闭合的「分组名称」列');
});

test('el-transfer 必须无内容显式闭合（回归锁定：成员条目曾显示成提示文案）', () => {
    const transfer = html.match(/<el-transfer\b[^>]*>([\s\S]*?)<\/el-transfer>/);
    assert.ok(transfer, '成员管理弹窗必须有 el-transfer，且必须显式闭合');
    // el-transfer 的默认插槽逐个渲染每个选项，插槽里有任何内容都会串进成员条目
    assert.equal(transfer[1].trim(), '',
        'el-transfer 内部必须为空：其默认插槽会逐个渲染每个成员条目，塞内容会让成员显示成该内容');
});
