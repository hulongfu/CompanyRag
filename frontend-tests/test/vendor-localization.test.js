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

// 本地静态资源（非 vendor 基线文件）也允许被页面引用，但仍必须是站内路径。
const LOCAL_ASSETS = new Set(['/auth-client.js']);

test('扫描覆盖 9 个模板，共 37 个资源引用（防零匹配假绿）', () => {
    assert.equal(templateNames.length, 9);
    const counts = pages.map(([name, html]) => [name, extractAssetRefs(html).length]);
    // mcp-status 原本不加载 vendor，但同样需要认证续期脚本
    assert.equal(counts.find(([n]) => n === 'mcp-status.html')[1], 1);
    // login.html 是拿凭证的入口，不引入 auth-client.js；其余 8 页各加 1 个 → 29 + 8
    assert.equal(counts.find(([n]) => n === 'login.html')[1], 3);
    assert.equal(counts.reduce((sum, [, n]) => sum + n, 0), 37);
    for (const [name, n] of counts) {
        assert.ok(n >= 1, `${name} 只提取到 ${n} 个引用`);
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

test('所有资源引用都是站内本地文件（/vendor/ 或白名单）且精确同名存在', () => {
    assert.ok(existsSync(VENDOR_DIR), 'static/vendor/ 目录不存在');
    const real = new Set(readdirSync(VENDOR_DIR));
    for (const [name, html] of pages) {
        for (const ref of extractAssetRefs(html)) {
            assert.ok(ref.startsWith('/vendor/') || LOCAL_ASSETS.has(ref),
                `${name} 引用了非本地路径: ${ref}`);
            if (ref.startsWith('/vendor/')) {
                assert.ok(real.has(fileNameOf(ref)), `${name} 引用 ${ref} 在 vendor 目录无精确同名文件`);
            } else {
                assert.ok(existsSync(join(RESOURCES, 'static', fileNameOf(ref))),
                    `${name} 引用 ${ref} 在 static 目录无精确同名文件`);
            }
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
