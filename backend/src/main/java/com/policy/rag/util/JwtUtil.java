package com.policy.rag.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 轻量 JWT 工具（HS256 签名），不额外引入第三方库，方便讲清原理：
 *
 * JWT 就是一串「三段式」字符串：header.payload.signature
 *   header    = {"alg":"HS256","typ":"JWT"} 的 Base64Url
 *   payload   = 载荷（这里放 uid、username、iat 签发时间、exp 过期时间）的 Base64Url
 *   signature = 用服务端密钥对「header.payload」做 HMAC-SHA256 的结果（Base64Url）
 *
 * 注意：payload 只是编码，不是加密——谁都能解出来看；它能防伪造，靠的是签名：
 * 改了 payload 不改签名，服务端重算签名对不上，直接拒绝。
 */
@Component
public class JwtUtil {

    /** 校验通过后解析出的载荷 */
    public record Payload(Long userId, String username, long expiresAt) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DECODER = Base64.getUrlDecoder();
    private static final String HEADER_JSON = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";

    private final byte[] secretBytes;
    private final long expireMinutes;

    public JwtUtil(@Value("${app.jwt.secret}") String secret,
                   @Value("${app.jwt.expire-minutes:120}") long expireMinutes) {
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.expireMinutes = expireMinutes;
    }

    /** 签发 token：登录/注册成功后调用 */
    public String createToken(Long userId, String username) {
        long now = System.currentTimeMillis() / 1000;
        long exp = now + expireMinutes * 60;
        try {
            String header = B64.encodeToString(HEADER_JSON.getBytes(StandardCharsets.UTF_8));
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("uid", userId);
            claims.put("username", username);
            claims.put("iat", now);
            claims.put("exp", exp);
            String payload = B64.encodeToString(MAPPER.writeValueAsBytes(claims));
            String signInput = header + "." + payload;
            return signInput + "." + B64.encodeToString(hmac(signInput));
        } catch (Exception e) {
            throw new IllegalStateException("生成 token 失败", e);
        }
    }

    /**
     * 校验 token 并解析载荷。
     * 任何一步不对（格式错、签名被改、已过期）都抛 IllegalArgumentException。
     */
    public Payload parseToken(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                throw new IllegalArgumentException("token 格式错误");
            }
            String signInput = parts[0] + "." + parts[1];
            byte[] expected = hmac(signInput);
            byte[] actual = B64_DECODER.decode(parts[2]);
            if (!MessageDigest.isEqual(expected, actual)) {
                throw new IllegalArgumentException("token 签名不匹配");
            }
            Map<?, ?> claims = MAPPER.readValue(B64_DECODER.decode(parts[1]), Map.class);
            long exp = ((Number) claims.get("exp")).longValue();
            if (System.currentTimeMillis() / 1000 >= exp) {
                throw new IllegalArgumentException("token 已过期");
            }
            long uid = ((Number) claims.get("uid")).longValue();
            return new Payload(uid, String.valueOf(claims.get("username")), exp);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("token 无效", e);
        }
    }

    private byte[] hmac(String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }
}
