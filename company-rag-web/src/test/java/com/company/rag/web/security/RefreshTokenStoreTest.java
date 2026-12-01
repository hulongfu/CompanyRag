package com.company.rag.web.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * RefreshTokenStore 单元测试（纯 Mockito，不连真 Redis）。
 *
 * <p>核心是 Lua 脚本的内容断言：轮换必须「先校验旧 jti 归属 → 删旧 → 写新」，
 * 且旧 token 复用时返回 0。只 mock execute 返回 1 而不看脚本，等于没测原子性。</p>
 */
class RefreshTokenStoreTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private RefreshTokenStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        store = new RefreshTokenStore(redis);
    }

    @Test
    void register_shouldStoreUserIdWithRefreshTtl() {
        store.register("jti-1", 42L, 604800000L);

        verify(valueOps).set("auth:refresh:jti:jti-1", "42", Duration.ofMillis(604800000L));
    }

    @Test
    void rotate_shouldUseAtomicLuaVerifyingOwnershipBeforeDeletingOld() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(1L);

        assertTrue(store.rotate("old-jti", "new-jti", 42L, 604800000L));

        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        ArgumentCaptor<List> keysCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(redis).execute(scriptCaptor.capture(), keysCaptor.capture(), argsCaptor.capture());

        String lua = scriptCaptor.getValue().getScriptAsString();
        assertTrue(lua.contains("redis.call('GET', KEYS[1])"), "必须先读旧 jti 归属");
        assertTrue(lua.contains("current ~= ARGV[1]"), "归属不符必须拒绝，防跨用户轮换");
        assertTrue(lua.contains("redis.call('DEL', KEYS[1])"), "旧 jti 必须删除");
        assertTrue(lua.contains("redis.call('SET', KEYS[2]"), "新 jti 必须写入");
        assertTrue(lua.contains("'PX'"), "新 jti 必须带 TTL");
        assertTrue(lua.indexOf("redis.call('GET'") < lua.indexOf("redis.call('DEL'") && lua.indexOf("redis.call('DEL'") < lua.indexOf("redis.call('SET'"),
                "顺序必须是 GET 校验 → DEL 旧 → SET 新");

        assertEquals(List.of("auth:refresh:jti:old-jti", "auth:refresh:jti:new-jti"), keysCaptor.getValue());
        assertArrayEquals(new Object[]{"42", "604800000"}, argsCaptor.getValue());
    }

    @Test
    void rotate_shouldReturnFalseWhenOldJtiAlreadyConsumed() {
        // 旧 jti 已被另一次刷新删掉 → Lua 返回 0 → 调用方必须拒绝，不能放行
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(0L);

        assertFalse(store.rotate("replayed-jti", "new-jti", 42L, 604800000L));
        verify(redis, never()).opsForValue();
    }

    @Test
    void revoke_shouldUseLuaCheckingOwnershipBeforeDelete() {
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);

        store.revoke("jti-1", 42L);

        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        ArgumentCaptor<List> keysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(scriptCaptor.capture(), keysCaptor.capture(), any());

        String lua = scriptCaptor.getValue().getScriptAsString();
        assertTrue(lua.contains("current ~= ARGV[1]"), "登出也只能删自己的 jti");
        assertTrue(lua.contains("redis.call('DEL'"));
        assertEquals(List.of("auth:refresh:jti:jti-1"), keysCaptor.getValue());
    }
}
