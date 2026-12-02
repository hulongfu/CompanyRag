/**
 * 统一认证请求客户端（所有受保护页面共用）。
 *
 * 为什么要共享：此前每个页面各自在 401 时 window.location.href = '/login'，
 * 而 localStorage 里的 refreshToken 从未被使用。access token 只有 2 小时，
 * 等于每 2 小时强制重登一次，正在输入的内容与流式回答上下文都会丢。
 *
 * 策略：
 *   1. 请求带鉴权头；401 先尝试 POST /api/auth/refresh；
 *   2. 刷新成功 → 轮换后的新 token 写回 localStorage → 用新 token 重试原请求一次；
 *   3. 并发 401 共用同一次刷新（单飞），避免后一次轮换把前一次的 refreshToken 作废；
 *   4. 无 refreshToken / 刷新失败 / 重试仍 401 → 清凭证跳登录。
 *
 * 不侵入业务：页面只需把 fetch 换成 AuthClient.apiFetch，并按返回 res 自行处理业务码。
 */
(function (global) {
    'use strict';

    var CREDENTIAL_KEYS = [
        'token', 'refreshToken', 'tenantIds', 'currentTenantId',
        'userId', 'role', 'displayName'
    ];
    var REFRESH_URL = '/api/auth/refresh';
    // 并发 401 共用同一次刷新；无论成功失败都要释放，否则后续过期永远拿不到新 token
    var refreshPromise = null;

    function authHeaders(extra) {
        var headers = {
            'X-Tenant-Id': localStorage.getItem('currentTenantId') || '1'
        };
        var token = localStorage.getItem('token');
        if (token) headers.Authorization = 'Bearer ' + token;
        if (extra) {
            Object.keys(extra).forEach(function (k) { headers[k] = extra[k]; });
        }
        return headers;
    }

    function clearCredentials() {
        CREDENTIAL_KEYS.forEach(function (k) { localStorage.removeItem(k); });
    }

    /** 跳登录页后要展示的过期原因。sessionStorage 是同步写入，跳转不会丢。 */
    var LOGOUT_REASON_KEY = '__logoutReason';

    function forceLogout(message) {
        clearCredentials();
        if (message) {
            // 本页的 ElMessage 会被紧接着的 location.href 卸载掉，入场动画来不及跑完，
            // 用户什么也看不到。原因改由登录页读取后展示。
            try {
                global.sessionStorage.setItem(LOGOUT_REASON_KEY, message);
            } catch (e) {
                // 隐私模式等禁用 storage 时降级：至少保证跳转本身不被阻断
            }
        }
        global.location.href = '/login';
    }

    /** 取出并清空待展示的过期原因，避免刷新登录页时重复弹出。 */
    function consumeLogoutReason() {
        try {
            var reason = global.sessionStorage.getItem(LOGOUT_REASON_KEY);
            if (reason) global.sessionStorage.removeItem(LOGOUT_REASON_KEY);
            return reason;
        } catch (e) {
            return null;
        }
    }

    /** refresh 返回的是完整 AuthResponse，且 refreshToken 每次轮换，必须整组写回。 */
    function applyAuthResponse(data) {
        if (!data) return;
        if (data.token) localStorage.setItem('token', data.token);
        if (data.refreshToken) localStorage.setItem('refreshToken', data.refreshToken);
        if (data.tenantIds) localStorage.setItem('tenantIds', JSON.stringify(data.tenantIds));
        if (data.currentTenantId !== undefined && data.currentTenantId !== null) {
            localStorage.setItem('currentTenantId', data.currentTenantId);
        }
        if (data.userId !== undefined && data.userId !== null) localStorage.setItem('userId', data.userId);
        if (data.role) localStorage.setItem('role', data.role);
        if (data.displayName) localStorage.setItem('displayName', data.displayName);
    }

    async function doRefresh() {
        var refreshToken = localStorage.getItem('refreshToken');
        if (!refreshToken) return false;
        try {
            var res = await fetch(REFRESH_URL, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ refreshToken: refreshToken })
            });
            var json = await res.json();
            if (!res.ok || !json || json.code !== 200 || !json.data || !json.data.token) {
                // 服务端真轮换后旧 jti 会被删：多 tab 同时 401 时，另一个 tab 可能已抢先
                // 刷新成功并写回同源 localStorage。本 tab 的刷新必然失败，但凭证已经是新的。
                // 重读一次：若 refreshToken 已变且 token 非空，视为刷新成功，绝不踢用户下线。
                var latest = localStorage.getItem('refreshToken');
                if (latest && latest !== refreshToken && localStorage.getItem('token')) {
                    return true;
                }
                return false;
            }
            applyAuthResponse(json.data);
            return true;
        } catch (e) {
            if (global.console) global.console.error('刷新令牌失败', e);
            return false;
        }
    }

    function refreshAccessToken() {
        if (!refreshPromise) {
            refreshPromise = doRefresh().then(
                function (ok) { refreshPromise = null; return ok; },
                function (err) { refreshPromise = null; throw err; }
            );
        }
        return refreshPromise;
    }

    /** 复制 options 并强制覆盖 Authorization，避免复用调用方传入的旧 token。 */
    function withFreshToken(options) {
        var opt = Object.assign({}, options || {});
        var headers = Object.assign({}, opt.headers || {});
        headers.Authorization = 'Bearer ' + (localStorage.getItem('token') || '');
        opt.headers = headers;
        return opt;
    }

    /** 带鉴权头的 fetch；401 自动续期并重试一次，失败时统一跳登录。 */
    async function apiFetch(url, options) {
        var opt = Object.assign({}, options || {});
        var headers = Object.assign({}, opt.headers || authHeaders());
        if (!headers['X-Tenant-Id']) {
            headers['X-Tenant-Id'] = localStorage.getItem('currentTenantId') || '1';
        }
        if (!headers['Authorization']) {
            var token = localStorage.getItem('token');
            if (token) headers.Authorization = 'Bearer ' + token;
        }
        opt.headers = headers;

        var res = await fetch(url, opt);
        if (res.status !== 401) return res;

        var refreshed = await refreshAccessToken();
        if (!refreshed) {
            forceLogout('登录已过期，请重新登录');
            return res;
        }

        var retried = await fetch(url, withFreshToken(opt));
        if (retried.status === 401) forceLogout('登录已过期，请重新登录');
        return retried;
    }

    global.AuthClient = {
        apiFetch: apiFetch,
        authHeaders: authHeaders,
        refreshAccessToken: refreshAccessToken,
        applyAuthResponse: applyAuthResponse,
        clearCredentials: clearCredentials,
        forceLogout: forceLogout,
        consumeLogoutReason: consumeLogoutReason
    };
})(window);
