/**
 * in-DOM 模板自闭合标签守卫。
 *
 * Vue 模板写在 HTML 里时由浏览器 HTML 解析器解析。自定义元素
 * （el-table-column / el-input / el-transfer 等）不是 void 元素，`<el-xxx ... />`
 * 会被解析成**只有开标签**，后续兄弟节点全部被嵌进该元素内部。这条守卫来自一起
 * 真实事故：分组表格「分组名称」列整列渲染为空、成员 transfer 每个条目都显示成
 * 下一行的提示文案。虽然分组 UI 一度下线又因外部画布链路恢复，守卫本身通用——
 * 任何自闭合自定义元素都会吞掉后续兄弟节点，故保留为全模板断言。
 *
 * 覆盖范围：templates/*.html 全部页面（不只 index.html）——新链路主入口
 * workflow-definitions.html 也纳入，防止后续往它加内容时重演同类陷阱。
 * 这类错误 JS 语法检查和 Vue 编译都发现不了（模板本身合法），只能在源码层面锁死。
 *
 * 另含管理后台与定义页的入口门禁守卫：按钮/页面按 localStorage.role 拦截普通用户，
 * 仅为体验层（避免扑空）；真正权限边界是写 API 的 ADMIN 硬门禁，页面路由必须 permitAll。
 *
 * 注意：这里的正则一律用线性写法（单一字符类），不得出现嵌套量词，
 * 否则在大页面上会退化成指数级回溯、把测试进程挂死。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const TEMPLATES_DIR = join(HERE, '..', '..', 'company-rag-web', 'src', 'main', 'resources', 'templates');
const TEMPLATE_FILES = readdirSync(TEMPLATES_DIR).filter(f => f.endsWith('.html'));
const indexHtml = readFileSync(join(TEMPLATES_DIR, 'index.html'), 'utf8');

function selfClosingCustomElements(source) {
    const offenders = [];
    for (const match of source.matchAll(/<(el-[a-z0-9-]+)\b[^>]*\/>/g)) {
        offenders.push(`第 ${source.slice(0, match.index).split('\n').length} 行 <${match[1]}>`);
    }
    return offenders;
}

test('templates/*.html 全部页面不得出现自闭合的自定义元素（in-DOM 模板会吞掉后续兄弟节点）', () => {
    assert.ok(TEMPLATE_FILES.length > 0, '必须扫描到至少一个模板文件（防止路径错误导致静默空跑）');
    const allOffenders = [];
    for (const file of TEMPLATE_FILES) {
        const html = readFileSync(join(TEMPLATES_DIR, file), 'utf8');
        for (const offender of selfClosingCustomElements(html)) {
            allOffenders.push(`${file}: ${offender}`);
        }
    }
    assert.deepEqual(allOffenders, [],
        'in-DOM 模板里自闭合不合法：浏览器把它当开标签，后续兄弟会被嵌进该元素内部');
});

test('守卫本身有效：自闭合写法必须被检出（防止正则失效导致静默空跑）', () => {
    assert.deepEqual(
        selfClosingCustomElements('<el-table-column prop="name" label="示例列" />'),
        ['第 1 行 <el-table-column>']);
    // 自闭合的原生 void 元素（br/img）不受影响
    assert.deepEqual(selfClosingCustomElements('<br/><img src="a.png"/>'), []);
});

test('审批分组表格保留「分组名称」列（回归锁定：该列曾整列渲染为空）', () => {
    assert.ok(/<el-table-column prop="name" label="分组名称">/.test(indexHtml),
        '审批分组表格必须有显式闭合的「分组名称」列');
});

test('el-transfer 必须无内容显式闭合（回归锁定：成员条目曾显示成提示文案）', () => {
    const transfer = indexHtml.match(/<el-transfer\b[^>]*>([\s\S]*?)<\/el-transfer>/);
    assert.ok(transfer, '成员管理弹窗必须有 el-transfer，且必须显式闭合');
    // el-transfer 的默认插槽逐个渲染每个选项，插槽里有任何内容都会串进成员条目
    assert.equal(transfer[1].trim(), '',
        'el-transfer 内部必须为空：其默认插槽会逐个渲染每个成员条目，塞内容会让成员显示成该内容');
});

test('管理后台「工作流定义」按钮仅 admin 可见（体验层门禁，避免普通用户扑空）', () => {
    const adminHtml = readFileSync(join(TEMPLATES_DIR, 'admin.html'), 'utf8');
    const button = adminHtml.match(/<button[^>]*@click="goWorkflow"[^>]*>/);
    assert.ok(button, '必须能定位到工作流定义按钮');
    assert.match(button[0], /v-if="role === 'admin'"/,
        `工作流定义按钮必须带 v-if="role === 'admin'"，实际为：${button[0]}`);
    assert.match(adminHtml, /const role = ref\(localStorage\.getItem\('role'\) \|\| 'user'\)/,
        `role 必须与 index.html 同源且缺省 user（fail-closed 隐藏管理入口）`);
    assert.match(adminHtml, /return \{ stats, role, goHome, goEval, goWorkflow \}/,
        'role 必须暴露给模板，否则 v-if 恒为 undefined');
});

test('定义页 guardAdmin 必须在 onMounted 中先于 load（页面路由 permitAll 后的前端门禁）', () => {
    const html = readFileSync(join(TEMPLATES_DIR, 'workflow-definitions.html'), 'utf8');
    assert.match(html, /function guardAdmin\(\)/,
        '必须保留 guardAdmin()：页面路由 permitAll，靠它在挂载时挡住非 admin');
    assert.match(html, /localStorage\.getItem\('role'\) !== 'admin'/,
        'guardAdmin 必须与 index.html 同源判定 role === admin');
    assert.match(html, /onMounted\(\(\) => \{ if \(guardAdmin\(\)\) load\(\); \}\)/,
        'onMounted 必须先过 guardAdmin 再 load，否则非 admin 仍会发出列表请求');
    assert.match(html, /window\.location\.replace\('\/index'\)/,
        '非 admin 必须被送回首页，而不是停留在空页面骨架');
});
