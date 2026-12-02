/**
 * 认证静默续期回归。
 *
 * 生产脚本 static/auth-client.js 直接被 vm 加载执行，不写副本：
 * 页面改了脚本而测试仍绿，等于没有护栏。
 *
 * 覆盖：
 *   1. 成功响应不触发刷新；
 *   2. 401 → 刷新 → 用新 token 重试原请求（含 refresh token 轮换写回）；
 *   3. 并发 401 共用一次刷新（单飞），避免多个请求互相把 refresh token 作废；
 *   4. 刷新失败 / 重试仍 401 / 无 refreshToken 才清凭证跳登录；
 *   5. 每个受保护页面都引入了共享脚本，不再各自裸跳登录。
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const WEB = join(ROOT, 'company-rag-web', 'src', 'main', 'resources');
const AUTH_CLIENT_PATH = join(WEB, 'static', 'auth-client.js');
const TEMPLATES = join(WEB, 'templates');
const PAGES = ['index.html', 'documents.html', 'admin.html', 'approval-center.html',
    'audit-log.html', 'eval.html', 'mcp-status.html', 'workflow-definitions.html'];

/** 构造隔离环境：localStorage / fetch / location / ElementPlus 全部可观测。 */
function createEnv(fetchImpl) {
    const store = {};
    const localStorage = {
        getItem: (k) => (Object.hasOwn(store, k) ? store[k] : null),
        setItem: (k, v) => { store[k] = String(v); },
        removeItem: (k) => { delete store[k]; },
    };
    let navigated = null;
    const messages = [];
    // forceLogout 不再直接弹提示（本页随即被跳转卸载，提示看不见），
    // 改为把原因写进 sessionStorage 交给登录页展示，这里必须同样可观测。
    const sessionStore = {};
    const sessionStorage = {
        getItem: (k) => (Object.hasOwn(sessionStore, k) ? sessionStore[k] : null),
        setItem: (k, v) => { sessionStore[k] = String(v); },
        removeItem: (k) => { delete sessionStore[k]; },
    };
    const win = {
        localStorage,
        sessionStorage,
        location: { set href(v) { navigated = v; }, get href() { return navigated; } },
        ElementPlus: { ElMessage: { error: (m) => messages.push(m) } },
        console: { error: () => {}, warn: () => {} },
    };
    win.window = win;
    const ctx = vm.createContext({
        window: win,
        localStorage,
        sessionStorage,
        ElementPlus: win.ElementPlus,
        console: win.console,
        fetch: fetchImpl || (async () => { throw new Error('fetchImpl 未配置'); }),
    });
    vm.runInContext(readFileSync(AUTH_CLIENT_PATH, 'utf8'), ctx, { filename: AUTH_CLIENT_PATH });
    return {
        client: win.AuthClient,
        store,
        sessionStore,
        messages,
        navigated: () => navigated,
    };
}

function okResponse(data) {
    return { status: 200, ok: true, json: async () => ({ code: 200, data }) };
}
function unauthResponse() {
    return { status: 401, ok: false, json: async () => ({ code: 401 }) };
}
const AUTH_DATA = {
    token: 'NEW_TOKEN', refreshToken: 'NEW_REFRESH',
    tenantIds: [1, 2], currentTenantId: 1,
    userId: 7, role: 'USER', displayName: 'tester',
};

// ---------- 行为 ----------

test('200 响应不触发刷新，也不写凭证', async () => {
    let calls = 0;
    const { client, store, navigated } = createEnv(async () => { calls++; return okResponse({ a: 1 }); });
    store.token = 'OLD';
    await client.apiFetch('/api/test');
    assert.equal(calls, 1, '成功请求不应多打一次 refresh');
    assert.equal(store.token, 'OLD');
    assert.equal(navigated(), null);
});

test('401 后刷新并用新 token 重试，轮换后的 refreshToken 必须写回', async () => {
    const urls = [];
    const authHeaders = [];
    const { client, store, navigated } = createEnv(async (url, opt) => {
        urls.push(url);
        authHeaders.push(opt && opt.headers);
        if (url === '/api/auth/refresh') return okResponse(AUTH_DATA);
        if (urls.filter((u) => u === '/api/test').length === 1) return unauthResponse();
        return okResponse({ ok: true });
    });
    store.token = 'OLD_TOKEN';
    store.refreshToken = 'OLD_REFRESH';

    const res = await client.apiFetch('/api/test');

    assert.equal(res.status, 200, '重试后应拿到成功响应');
    assert.deepEqual(urls, ['/api/test', '/api/auth/refresh', '/api/test']);
    assert.equal(authHeaders[0].Authorization, 'Bearer OLD_TOKEN');
    assert.equal(authHeaders[2].Authorization, 'Bearer NEW_TOKEN', '重试必须带刷新后的 token');
    assert.equal(store.token, 'NEW_TOKEN');
    assert.equal(store.refreshToken, 'NEW_REFRESH', 'refresh 是轮换式的，旧 token 会被作废，必须写回新值');
    assert.equal(store.displayName, 'tester');
    assert.equal(navigated(), null, '刷新成功不得跳登录');
});

test('并发 401 只刷新一次（单飞）', async () => {
    let refreshCount = 0;
    let releaseBiz;
    const bizGate = new Promise((r) => { releaseBiz = r; });
    const { client, store } = createEnv(async (url) => {
        if (url === '/api/auth/refresh') { refreshCount++; return okResponse(AUTH_DATA); }
        await bizGate;
        return unauthResponse();
    });
    store.refreshToken = 'R';

    const p1 = client.apiFetch('/api/a');
    const p2 = client.apiFetch('/api/b');
    releaseBiz();
    await Promise.all([p1, p2]);

    assert.equal(refreshCount, 1, '并发 401 若各自刷新，先签发的 refreshToken 会被后一次轮换作废');
});

test('refresh 接口返回非 200：清凭证并跳登录', async () => {
    const { client, store, navigated, sessionStore } = createEnv(async (url) =>
        url === '/api/auth/refresh' ? unauthResponse() : unauthResponse());
    store.token = 'T';
    store.refreshToken = 'R';
    store.role = 'USER';

    await client.apiFetch('/api/test');

    assert.equal(store.token, undefined);
    assert.equal(store.refreshToken, undefined);
    assert.equal(store.role, undefined);
    assert.equal(navigated(), '/login');
    // 跳转后本页立刻卸载，直接弹的提示用户看不见；原因必须暂存给登录页展示
    assert.ok(sessionStore.__logoutReason, '跳登录前必须暂存可见原因');
    assert.match(sessionStore.__logoutReason, /过期/, '原因需说明是登录过期');
});

test('重试后仍 401：立即跳登录，不无限重试', async () => {
    let fetches = 0;
    const { client, store, navigated } = createEnv(async (url) => {
        fetches++;
        if (url === '/api/auth/refresh') return okResponse(AUTH_DATA);
        return unauthResponse();
    });
    store.refreshToken = 'R';
    await client.apiFetch('/api/test');
    assert.equal(fetches, 3, '业务请求最多两次（原始 + 重试）');
    assert.equal(navigated(), '/login');
});

test('没有 refreshToken 时直接跳登录，不打 refresh 接口', async () => {
    let refreshCalled = false;
    const { client, navigated } = createEnv(async (url) => {
        if (url === '/api/auth/refresh') { refreshCalled = true; return okResponse(AUTH_DATA); }
        return unauthResponse();
    });
    await client.apiFetch('/api/test');
    assert.equal(refreshCalled, false);
    assert.equal(navigated(), '/login');
});

// ---------- 服务端真轮换后的多 tab 竞态 ----------

test('刷新失败但 localStorage 已被其它 tab 轮换：视为成功，不踢登录', async () => {
    // 场景：tab A 与 tab B 同时发 401。A 先刷新成功写回新 token，B 的 refresh 请求
    // 因旧 jti 已被服务端删掉而返回 401。此时 B 重读 localStorage 应发现新凭证，
    // 用新 token 重试即可；直接 forceLogout 会把无辜用户踢下线。
    const OLD = { token: 'old-access', refreshToken: 'old-refresh' };
    const NEW = { token: 'new-access', refreshToken: 'new-refresh' };
    let refreshCalls = 0;
    const env2 = createEnv(async (url, opts) => {
        if (url === '/api/auth/refresh') {
            refreshCalls++;
            // tab A 已写回：此时 localStorage 里的 refreshToken 已不是本次发出去的那个
            env2.store.token = NEW.token;
            env2.store.refreshToken = NEW.refreshToken;
            return { ok: false, status: 401, json: async () => ({ code: 401, msg: '已被使用' }) };
        }
        if (url === '/api/test') {
            if ((opts.headers || {})['Authorization'] === 'Bearer new-access') {
                return { ok: true, status: 200, json: async () => ({ code: 200 }) };
            }
            return { ok: false, status: 401, json: async () => ({ code: 401 }) };
        }
        throw new Error('unexpected url ' + url);
    });
    env2.store.token = OLD.token;
    env2.store.refreshToken = OLD.refreshToken;

    const res = await env2.client.apiFetch('/api/test', { method: 'POST', body: '{}' });
    assert.equal(res.status, 200, '应用新凭证重试成功');
    assert.equal(env2.navigated(), null, '不得跳登录');
    assert.equal(refreshCalls, 1, '只发一次刷新请求');
    assert.equal(env2.store.refreshToken, NEW.refreshToken, '保留 tab A 写回的新凭证');
});

test('刷新失败且 localStorage 仍是旧凭证：才清凭证跳登录', async () => {
    const { client, store, navigated } = createEnv(async (url) => {
        if (url === '/api/auth/refresh') {
            return { ok: false, status: 401, json: async () => ({ code: 401 }) };
        }
        return unauthResponse();
    });
    store.token = 'old-access';
    store.refreshToken = 'old-refresh';
    await client.apiFetch('/api/test');
    assert.equal(navigated(), '/login', '真失败必须跳登录');
    assert.equal(store.refreshToken, undefined, '真失败必须清凭证');
});

// ---------- 接线守卫 ----------

test('所有受保护页面必须引入共享续期脚本', () => {
    for (const page of PAGES) {
        const html = readFileSync(join(TEMPLATES, page), 'utf8');
        assert.match(html, /<script src="\/auth-client\.js"><\/script>/,
            `${page} 未引入 auth-client.js：该页 token 过期仍会被直接踢出`);
    }
});

test('受保护页面的 401 分支不得再各自裸跳登录', () => {
    for (const page of PAGES) {
        const html = readFileSync(join(TEMPLATES, page), 'utf8');
        // 允许 forceLogout 内部与登出按钮跳登录；不允许 res.status === 401 后直接赋值 href
        const bareJump = /status\s*===\s*401[\s\S]{0,200}?window\.location\.href\s*=\s*['"]\/login['"]/;
        assert.doesNotMatch(html, bareJump,
            `${page} 仍有裸跳登录分支：应先走 AuthClient 的静默续期`);
    }
});

// 写入端与读取端分居两个文件（login.html 是凭证入口，不引入 auth-client.js），
// key 只能各写一份字面量。这里锁死两者一致 + 读取端确实渲染，防止改一处漏另一处
// 导致过期提示静默失效。
test('登录页必须读取并渲染 auth-client 写入的登出原因', () => {
    const clientSrc = readFileSync(AUTH_CLIENT_PATH, 'utf8');
    const loginHtml = readFileSync(join(TEMPLATES, 'login.html'), 'utf8');

    const writeKey = clientSrc.match(/LOGOUT_REASON_KEY\s*=\s*['"]([^'"]+)['"]/);
    assert.ok(writeKey, 'auth-client.js 未定义 LOGOUT_REASON_KEY，写入端已失效');

    const readKey = loginHtml.match(/LOGOUT_REASON_KEY\s*=\s*['"]([^'"]+)['"]/);
    assert.ok(readKey, 'login.html 未定义 LOGOUT_REASON_KEY，读取端已失效');
    assert.equal(readKey[1], writeKey[1],
        `登出原因 key 漂移：写入端 ${writeKey[1]} / 读取端 ${readKey[1]}，过期提示会静默消失`);

    // 读取必须发生在页面初始化（v-if 绑定的 ref 有值）而非某次点击之后
    assert.match(loginHtml, /sessionStorage\.getItem\(LOGOUT_REASON_KEY\)/,
        'login.html 未读取登出原因');
    assert.match(loginHtml, /sessionStorage\.removeItem\(LOGOUT_REASON_KEY\)/,
        'login.html 读取后未清除，刷新登录页会重复提示');
    // 渲染载体：el-alert 绑定 logoutReason，且该 ref 已从 setup 返回
    assert.match(loginHtml, /v-if="logoutReason"/, 'login.html 未把登出原因渲染到页面');
    assert.match(loginHtml, /return \{[^}]*logoutReason/, 'setup 未返回 logoutReason，模板取不到值');
});
