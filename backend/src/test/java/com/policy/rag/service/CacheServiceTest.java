package com.policy.rag.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * CacheService 单元测试（Mock Redis）：key 组成、线路/模式隔离、问题归一化、空答案跳过与 Redis 故障降级。
 */
@ExtendWith(MockitoExtension.class)
class CacheServiceTest {

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private ValueOperations<String, String> ops;

    private CacheService cache() {
        return new CacheService(redis, 30);
    }

    @Test
    @SuppressWarnings("unchecked")
    void keyFormatAndRouteIsolation() {
        when(redis.opsForValue()).thenReturn(ops);
        CacheService cache = cache();

        cache.put("A", "今天天气怎么样", "答案A");
        cache.put("B", "今天天气怎么样", "答案B");
        ArgumentCaptor<String> keyCap = ArgumentCaptor.forClass(String.class);
        verify(ops, times(2)).set(keyCap.capture(), anyString(), eq(Duration.ofMinutes(30)));

        List<String> keys = keyCap.getAllValues();
        assertTrue(keys.get(0).matches("rag:cache:A:[0-9a-f]{16}"), "A 线 key 格式不对: " + keys.get(0));
        assertTrue(keys.get(1).matches("rag:cache:B:[0-9a-f]{16}"), "B 线 key 格式不对: " + keys.get(1));
        assertNotEquals(keys.get(0), keys.get(1), "A/B 两线缓存必须隔离");
        // 同一问题哈希后缀一致，仅线路段不同
        assertEquals(keys.get(0).substring("rag:cache:A:".length()),
                keys.get(1).substring("rag:cache:B:".length()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void modeKeyIsSeparatedFromPlainKey() {
        when(redis.opsForValue()).thenReturn(ops);
        CacheService cache = cache();

        cache.put("A", "AUTO", "同一个问题", "自动模式答案");
        cache.put("A", "同一个问题", "仅本地答案");
        ArgumentCaptor<String> keyCap = ArgumentCaptor.forClass(String.class);
        verify(ops, times(2)).set(keyCap.capture(), anyString(), eq(Duration.ofMinutes(30)));

        List<String> keys = keyCap.getAllValues();
        assertTrue(keys.get(0).matches("rag:cache:A:AUTO:[0-9a-f]{16}"));
        assertTrue(keys.get(1).matches("rag:cache:A:[0-9a-f]{16}"));
        assertNotEquals(keys.get(0), keys.get(1));
    }

    @Test
    @SuppressWarnings("unchecked")
    void questionWhitespaceIsNormalizedBeforeHashing() {
        when(redis.opsForValue()).thenReturn(ops);
        CacheService cache = cache();

        cache.put("A", "  今天   天气 ", "a");
        cache.put("A", "今天 天气", "b");
        ArgumentCaptor<String> keyCap = ArgumentCaptor.forClass(String.class);
        verify(ops, times(2)).set(keyCap.capture(), anyString(), eq(Duration.ofMinutes(30)));
        assertEquals(keyCap.getAllValues().get(0), keyCap.getAllValues().get(1),
                "首尾空白与连续空白压缩后应命中同一个 key");
    }

    @Test
    void blankAnswerIsNotCached() {
        CacheService cache = cache();
        cache.put("A", "问题", null);
        cache.put("A", "问题", "   ");
        verifyNoInteractions(redis);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getReturnsCachedValueAndCountsHitAndMiss() {
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(null, "缓存里的答案");
        CacheService cache = cache();

        assertNull(cache.get("A", "问题"));
        assertEquals("缓存里的答案", cache.get("A", "问题"));

        Map<String, Object> stats = cache.stats();
        assertEquals(1L, stats.get("hit"));
        assertEquals(1L, stats.get("miss"));
        assertEquals(30L, stats.get("ttlMinutes"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureDegradesToNullAndDoesNotThrowOnPut() {
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenThrow(new RuntimeException("Redis down"));
        doThrow(new RuntimeException("MISCONF")).when(ops).set(anyString(), anyString(), any(Duration.class));
        CacheService cache = cache();

        assertNull(cache.get("A", "问题"), "Redis 读取失败应降级为未命中");
        assertDoesNotThrow(() -> cache.put("A", "问题", "答案"), "Redis 写入失败不应影响问答");
        assertEquals(1L, cache.stats().get("miss"));
    }
}
