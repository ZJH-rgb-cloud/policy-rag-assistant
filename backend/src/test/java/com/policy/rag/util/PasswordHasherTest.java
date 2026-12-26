package com.policy.rag.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PasswordHasher 单元测试：随机盐、可验证、错误密码与损坏格式（PBKDF2 120k 轮，测试稍慢属正常）。
 */
class PasswordHasherTest {

    private final PasswordHasher hasher = new PasswordHasher();

    @Test
    void hashMatchesOriginalPassword() {
        String stored = hasher.hash("demo123");
        assertTrue(stored.startsWith("pbkdf2_sha256$120000$"), "格式应为 pbkdf2_sha256$迭代次数$盐$哈希");
        assertEquals(4, stored.split("\\$").length);
        assertTrue(hasher.matches("demo123", stored));
    }

    @Test
    void wrongPasswordDoesNotMatch() {
        String stored = hasher.hash("demo123");
        assertFalse(hasher.matches("demo124", stored));
        assertFalse(hasher.matches("", stored));
    }

    @Test
    void samePasswordGetsDifferentSaltAndDifferentHash() {
        String h1 = hasher.hash("demo123");
        String h2 = hasher.hash("demo123");
        assertNotEquals(h1, h2, "每次都要重新随机盐，不能出现相同哈希");
        assertTrue(hasher.matches("demo123", h1));
        assertTrue(hasher.matches("demo123", h2));
    }

    @Test
    void malformedOrNullStoredHashReturnsFalseInsteadOfThrowing() {
        assertFalse(hasher.matches(null, hasher.hash("demo123")));
        assertFalse(hasher.matches("demo123", null));
        assertFalse(hasher.matches("demo123", "not-a-valid-format"));
        assertFalse(hasher.matches("demo123", "pbkdf2_sha256$abc$%%%$***"));
    }
}
