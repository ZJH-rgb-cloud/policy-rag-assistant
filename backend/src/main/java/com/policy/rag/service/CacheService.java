package com.policy.rag.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redis 问答缓存（2026-12-17 新增）。
 *
 * 设计：
 *  - key   = rag:cache:{线路A/B}:{问题 SHA-256 前 16 位}（问题先归一化：去首尾空格 + 连续空白压成一个）
 *  - value = 大模型返回的答案全文
 *  - TTL   = app.cache.ttl-minutes（默认 30 分钟）
 *  - 线路 A / B 分开缓存，互不污染
 *  - Redis 宕机时自动降级：读不到就当未命中，写不进只打警告，问答仍可用
 *  - 文档入库 / 删除后调用 clear()，避免旧答案与新文档不一致
 */
@Service
public class CacheService {

    private static final Logger log = LoggerFactory.getLogger(CacheService.class);
    private static final String PREFIX = "rag:cache:";

    private final StringRedisTemplate redis;
    private final Duration ttl;

    /** 进程内统计：本次启动以来命中 / 未命中次数（配合 /rag/cache/stats 演示） */
    private final AtomicLong hit = new AtomicLong();
    private final AtomicLong miss = new AtomicLong();

    public CacheService(StringRedisTemplate redis,
                        @Value("${app.cache.ttl-minutes:30}") long ttlMinutes) {
        this.redis = redis;
        this.ttl = Duration.ofMinutes(ttlMinutes);
    }

    /** 取缓存：命中返回值，未命中或 Redis 不可用返回 null */
    public String get(String route, String question) {
        try {
            String v = redis.opsForValue().get(key(route, question));
            if (v != null) {
                hit.incrementAndGet();
                return v;
            }
        } catch (Exception e) {
            log.warn("[缓存] Redis 读取失败，本次降级为直连：{}", e.getMessage());
        }
        miss.incrementAndGet();
        return null;
    }

    /** 写缓存：失败只告警，不影响问答 */
    public void put(String route, String question, String answer) {
        if (answer == null || answer.isBlank()) {
            return;
        }
        try {
            redis.opsForValue().set(key(route, question), answer, ttl);
        } catch (Exception e) {
            log.warn("[缓存] Redis 写入失败，已跳过：{}", e.getMessage());
        }
    }

    /**
     * 带“模式”的取缓存（2026-12-23 新增，给智能助手用）：
     * key = rag:cache:{线路}:{模式}:{问题哈希}，避免“仅本地没找到”与“自动模式答出来”互相串缓存。
     */
    public String get(String route, String mode, String question) {
        try {
            String v = redis.opsForValue().get(key(route, mode, question));
            if (v != null) {
                hit.incrementAndGet();
                return v;
            }
        } catch (Exception e) {
            log.warn("[缓存] Redis 读取失败，本次降级为直连：{}", e.getMessage());
        }
        miss.incrementAndGet();
        return null;
    }

    /** 带“模式”的写缓存（智能助手用） */
    public void put(String route, String mode, String question, String answer) {
        if (answer == null || answer.isBlank()) {
            return;
        }
        try {
            redis.opsForValue().set(key(route, mode, question), answer, ttl);
        } catch (Exception e) {
            log.warn("[缓存] Redis 写入失败，已跳过：{}", e.getMessage());
        }
    }

    /** 清空全部问答缓存（文档入库 / 删除后调用），返回删除的 key 数量 */
    public long clear() {
        try {
            List<String> keys = scanKeys();
            if (keys.isEmpty()) {
                return 0;
            }
            Long n = redis.delete(keys);
            return n == null ? 0 : n;
        } catch (Exception e) {
            log.warn("[缓存] 清理失败：{}", e.getMessage());
            return 0;
        }
    }

    /** 缓存统计（给 /rag/cache/stats 用） */
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", available());
        m.put("cachedKeys", countKeys());
        m.put("hit", hit.get());
        m.put("miss", miss.get());
        m.put("ttlMinutes", ttl.toMinutes());
        return m;
    }

    /** Redis 是否可用（PING） */
    public boolean available() {
        try (RedisConnection conn = redis.getConnectionFactory().getConnection()) {
            return "PONG".equalsIgnoreCase(conn.ping());
        } catch (Exception e) {
            return false;
        }
    }

    private long countKeys() {
        try {
            return scanKeys().size();
        } catch (Exception e) {
            return -1;
        }
    }

    /** 用 SCAN 遍历本应用前缀的 key（不用 KEYS，避免阻塞 Redis） */
    private List<String> scanKeys() {
        List<String> keys = new ArrayList<>();
        ScanOptions opts = ScanOptions.scanOptions().match(PREFIX + "*").count(200).build();
        try (Cursor<String> cursor = redis.scan(opts)) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        }
        return keys;
    }

    private String key(String route, String question) {
        String q = question == null ? "" : question.trim().replaceAll("\\s+", " ");
        return PREFIX + route.toUpperCase(Locale.ROOT) + ":" + sha256Hex(q).substring(0, 16);
    }

    private String key(String route, String mode, String question) {
        String q = question == null ? "" : question.trim().replaceAll("\\s+", " ");
        return PREFIX + route.toUpperCase(Locale.ROOT) + ":" + mode.toUpperCase(Locale.ROOT)
                + ":" + sha256Hex(q).substring(0, 16);
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
