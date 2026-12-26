package com.policy.rag.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JwtUtil 单元测试：签发/解析、篡改与过期保护（纯算法，不起 Spring）。
 */
class JwtUtilTest {

    private static final String SECRET = "unit-test-secret-at-least-32-bytes-long!!";

    @Test
    void createAndParseToken() {
        JwtUtil util = new JwtUtil(SECRET, 120);
        String token = util.createToken(7L, "demo01");

        String[] parts = token.split("\\.");
        assertEquals(3, parts.length, "JWT 应为 header.payload.signature 三段");

        JwtUtil.Payload payload = util.parseToken(token);
        assertEquals(7L, payload.userId());
        assertEquals("demo01", payload.username());
        assertTrue(payload.expiresAt() > System.currentTimeMillis() / 1000);
    }

    @Test
    void tamperedPayloadIsRejected() {
        JwtUtil util = new JwtUtil(SECRET, 120);
        String token = util.createToken(1L, "demo01");
        String[] parts = token.split("\\.");
        // 改掉 payload 最后一个字符（不碰签名）
        String payload = parts[1];
        char last = payload.charAt(payload.length() - 1);
        char replaced = last == 'A' ? 'B' : 'A';
        String tampered = parts[0] + "." + payload.substring(0, payload.length() - 1) + replaced + "." + parts[2];

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> util.parseToken(tampered));
        assertNotNull(ex.getMessage());
    }

    @Test
    void tokenSignedByAnotherSecretIsRejected() {
        JwtUtil issuer = new JwtUtil(SECRET, 120);
        JwtUtil verifier = new JwtUtil("another-secret-that-is-also-long-enough!!", 120);
        String token = issuer.createToken(1L, "demo01");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> verifier.parseToken(token));
        assertTrue(ex.getMessage().contains("签名") || ex.getMessage().contains("无效"));
    }

    @Test
    void expiredTokenIsRejected() {
        // 有效期 0 分钟：exp = 签发时刻，解析时 now >= exp → 过期
        JwtUtil util = new JwtUtil(SECRET, 0);
        String token = util.createToken(1L, "demo01");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> util.parseToken(token));
        assertTrue(ex.getMessage().contains("过期"));
    }

    @Test
    void malformedTokenIsRejected() {
        JwtUtil util = new JwtUtil(SECRET, 120);
        assertThrows(IllegalArgumentException.class, () -> util.parseToken("not-a-jwt"));
        assertThrows(IllegalArgumentException.class, () -> util.parseToken("a.b"));
        assertThrows(IllegalArgumentException.class, () -> util.parseToken("a.b.c"));
    }
}
