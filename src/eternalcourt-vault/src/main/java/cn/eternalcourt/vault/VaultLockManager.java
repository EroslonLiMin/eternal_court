package cn.eternalcourt.vault;

import org.bukkit.configuration.file.FileConfiguration;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.params.SetParams;

import java.util.Collections;
import java.util.UUID;

/**
 * Redis-backed distributed lock ensuring a player's warehouse can only be mutated
 * by one server node at any point in time (anti-dupe lock across zones).
 */
public final class VaultLockManager {
    private static final String LOCK_PREFIX = "ec:vault:lock:";
    private static final String UNLOCK_LUA =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";
    private static final String RENEW_LUA =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end";

    private final JedisPool pool;
    private final String serverId;
    private final long lockTtlMs;

    public VaultLockManager(FileConfiguration cfg) {
        this.serverId = cfg.getString("server-id", "zone-a");
        this.lockTtlMs = Math.max(5000L, cfg.getLong("redis.lock-ttl-ms", 15000L));

        String host = cfg.getString("redis.host", "127.0.0.1");
        int port = cfg.getInt("redis.port", 6379);
        String password = cfg.getString("redis.password", "");

        JedisPoolConfig pc = new JedisPoolConfig();
        pc.setMaxTotal(12);
        pc.setMaxIdle(4);
        pc.setMinIdle(1);
        pc.setTestOnBorrow(false);
        pc.setTestWhileIdle(true);
        pc.setTimeBetweenEvictionRuns(java.time.Duration.ofSeconds(30));

        if (password != null && !password.isEmpty()) {
            this.pool = new JedisPool(pc, host, port, 2000, password);
        } else {
            this.pool = new JedisPool(pc, host, port, 2000);
        }
        try (Jedis j = pool.getResource()) {
            if (!"PONG".equalsIgnoreCase(j.ping())) {
                throw new IllegalStateException("Redis PING failed");
            }
        }
    }

    public String tryAcquire(UUID playerUuid) {
        String token = serverId + ":" + UUID.randomUUID();
        String key = LOCK_PREFIX + playerUuid;
        try (Jedis j = pool.getResource()) {
            String res = j.set(key, token, SetParams.setParams().nx().px(lockTtlMs));
            return "OK".equals(res) ? token : null;
        }
    }

    public boolean renew(UUID playerUuid, String token) {
        if (token == null) return false;
        String key = LOCK_PREFIX + playerUuid;
        try (Jedis j = pool.getResource()) {
            Object res = j.eval(RENEW_LUA, Collections.singletonList(key),
                    java.util.List.of(token, String.valueOf(lockTtlMs)));
            return Long.valueOf(1L).equals(res);
        } catch (Exception e) {
            return false;
        }
    }

    public void release(UUID playerUuid, String token) {
        if (token == null) return;
        String key = LOCK_PREFIX + playerUuid;
        try (Jedis j = pool.getResource()) {
            j.eval(UNLOCK_LUA, Collections.singletonList(key), Collections.singletonList(token));
        } catch (Exception ignored) {
        }
    }

    public void close() {
        if (pool != null && !pool.isClosed()) {
            pool.close();
        }
    }
}
