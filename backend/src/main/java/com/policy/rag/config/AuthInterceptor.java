package com.policy.rag.config;

import com.policy.rag.util.JwtUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 登录鉴权拦截器：所有受保护的接口在进入 Controller 之前，先在这里验 token。
 *
 * 流程：浏览器发请求时带上请求头 Authorization: Bearer <token>
 *   → 拦截器取出 token → JwtUtil 校验签名和有效期
 *   → 通过：把 userId / username 放进 request 属性，继续往后走
 *   → 不通过：直接返回 HTTP 401 + JSON，后面 Controller 根本不会执行
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private final JwtUtil jwtUtil;

    public AuthInterceptor(JwtUtil jwtUtil) {
        this.jwtUtil = jwtUtil;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // 跨域预检请求（OPTIONS）不带 token，必须直接放行
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            try {
                JwtUtil.Payload payload = jwtUtil.parseToken(header.substring(7).trim());
                request.setAttribute("userId", payload.userId());
                request.setAttribute("username", payload.username());
                return true;
            } catch (Exception ignored) {
                // 无效/过期 token 统一走下面返回 401
            }
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":401,\"msg\":\"未登录或登录已过期，请重新登录\",\"data\":null}");
        return false;
    }
}
