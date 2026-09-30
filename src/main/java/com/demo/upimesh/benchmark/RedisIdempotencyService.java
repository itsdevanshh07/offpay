package com.demo.upimesh.benchmark;

import com.demo.upimesh.service.IdempotencyService;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.params.SetParams;

/**
 * Distributed idempotency service backed by a real Redis server using SETNX + TTL.
 *
 * Implements the exact same contract and public interface as IdempotencyService:
 * - claim(hash) returns true on the first call, false on every subsequent call.
 * - Atomic across concurrent threads or distributed bridge instances.
 */
public class RedisIdempotencyService extends IdempotencyService implements AutoCloseable {

    private final JedisPool jedisPool;
    private final long ttlSeconds;

    public RedisIdempotencyService(JedisPool jedisPool, long ttlSeconds) {
        this.jedisPool = jedisPool;
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public boolean claim(String packetHash) {
        try (Jedis jedis = jedisPool.getResource()) {
            String res = jedis.set("idempotency:" + packetHash,
                    String.valueOf(System.currentTimeMillis()),
                    SetParams.setParams().nx().ex(ttlSeconds));
            return "OK".equalsIgnoreCase(res);
        }
    }

    @Override
    public int size() {
        try (Jedis jedis = jedisPool.getResource()) {
            return (int) jedis.dbSize();
        }
    }

    @Override
    public void clear() {
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.flushDB();
        }
    }

    @Override
    public void evictExpired() {
        // Redis handles TTL eviction natively.
    }

    @Override
    public void close() {
        if (jedisPool != null && !jedisPool.isClosed()) {
            jedisPool.close();
        }
    }
}
