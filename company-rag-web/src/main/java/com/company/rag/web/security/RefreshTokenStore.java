package com.company.rag.web.security;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Refresh Token 服务端白名单（jti → userId，TTL = refresh 有效期）。
 *
 * <p>为什么必须有：JWT 无状态，签发后无法收回。若不存白名单，旧 refreshToken 在
 * 7 天有效期内可无限换凭证，「每次刷新签发新 token」只是换字符串，不构成轮换。
 * 本类让轮换成为真动作——旧 jti 用完即删，再用返回 0（调用方转 401）。</p>
 *
 * <p>不吊销用户其它会话：只删当前 jti。多 tab 场景下 A 刷新不会让 B 的会话失效，
 * 避免「重放即吊销全部」把无辜用户踢下线。若将来要做重放吊销，须先做跨 tab 协调。</p>
 */
@Component
@RequiredArgsConstructor
public class RefreshTokenStore {

    /** 白名单键前缀。jti 为 UUID，不含冒号，无键注入风险。 */
    private static final String KEY_PREFIX = "auth:refresh:jti:";

    private static final RedisScript<Long> ROTATE_SCRIPT = new DefaultRedisScript<>(
            // KEYS[1]=旧 jti 键, KEYS[2]=新 jti 键; ARGV[1]=期望 userId, ARGV[2]=TTL(ms)
            // 先校验归属再删旧写新：原子执行，杜绝并发刷新互相作废
            "local current = redis.call('GET', KEYS[1])\n" +
            "if current ~= ARGV[1] then\n" +
            "    return 0\n" +
            "end\n" +
            "redis.call('DEL', KEYS[1])\n" +
            "redis.call('SET', KEYS[2], ARGV[1], 'PX', ARGV[2])\n" +
            "return 1\n",
            Long.class);

    private static final RedisScript<Long> REVOKE_SCRIPT = new DefaultRedisScript<>(
            // KEYS[1]=jti 键; ARGV[1]=期望 userId。登出只删自己会话，不能删他人
            "local current = redis.call('GET', KEYS[1])\n" +
            "if current ~= ARGV[1] then\n" +
            "    return 0\n" +
            "end\n" +
            "return redis.call('DEL', KEYS[1])\n",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    private static String key(String jti) {
        return KEY_PREFIX + jti;
    }

    /** 登录时登记新会话；TTL 与 refresh token 有效期一致，避免 Redis 里留僵尸键。 */
    public void register(String jti, Long userId, long ttlMillis) {
        redisTemplate.opsForValue().set(key(jti), String.valueOf(userId), Duration.ofMillis(ttlMillis));
    }

    /**
     * 原子轮换：校验旧 jti 存在且归属 userId → 删旧 → 写新（带 TTL）。
     *
     * @return true 轮换成功；false 旧 jti 不存在/已用/属于别人（调用方必须返回 401）
     */
    public boolean rotate(String oldJti, String newJti, Long userId, long ttlMillis) {
        if (oldJti == null || newJti == null || userId == null) {
            return false;
        }
        Long result = redisTemplate.execute(ROTATE_SCRIPT,
                List.of(key(oldJti), key(newJti)), String.valueOf(userId), String.valueOf(ttlMillis));
        return result != null && result == 1L;
    }

    /** 登出吊销当前 jti；归属不符或已过期返回 false，不影响会话其它部分。 */
    public boolean revoke(String jti, Long userId) {
        if (jti == null || userId == null) {
            return false;
        }
        Long result = redisTemplate.execute(REVOKE_SCRIPT, List.of(key(jti)), String.valueOf(userId));
        return result != null && result == 1L;
    }
}
