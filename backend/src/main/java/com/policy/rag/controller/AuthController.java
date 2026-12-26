package com.policy.rag.controller;

import com.policy.rag.common.Result;
import com.policy.rag.dto.AuthRequest;
import com.policy.rag.entity.SysUser;
import com.policy.rag.mapper.SysUserMapper;
import com.policy.rag.util.JwtUtil;
import com.policy.rag.util.PasswordHasher;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 登录 / 注册接口（这两个接口本身不需要登录，其余接口由 AuthInterceptor 拦截）
 *
 * POST /api/auth/register  注册，成功即自动登录（直接返回 token）
 * POST /api/auth/login     登录，成功返回 token
 * GET  /api/auth/me        用当前 token 换用户信息（验证 token 还有没有效）
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final SysUserMapper userMapper;
    private final PasswordHasher passwordHasher;
    private final JwtUtil jwtUtil;

    public AuthController(SysUserMapper userMapper, PasswordHasher passwordHasher, JwtUtil jwtUtil) {
        this.userMapper = userMapper;
        this.passwordHasher = passwordHasher;
        this.jwtUtil = jwtUtil;
    }

    @PostMapping("/register")
    public Result<Map<String, Object>> register(@Valid @RequestBody AuthRequest req) {
        String username = req.getUsername() == null ? "" : req.getUsername().trim();
        String password = req.getPassword() == null ? "" : req.getPassword();
        if (!username.matches("^[A-Za-z0-9_]{3,20}$")) {
            return Result.fail("用户名需为 3-20 位字母、数字或下划线");
        }
        if (password.length() < 6 || password.length() > 32) {
            return Result.fail("密码长度需为 6-32 位");
        }
        if (userMapper.selectByUsername(username) != null) {
            return Result.fail("用户名已存在，请直接登录");
        }
        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPassword(passwordHasher.hash(password)); // 只存哈希，不存明文
        user.setNickname(username);
        // 第一个注册的用户自动成为管理员（方便新部署后直接进评测页），之后注册的都是普通用户；
        // 已有数据库由管理员用 SQL 指定角色：UPDATE sys_user SET role='ADMIN' WHERE username='...'
        user.setRole(userMapper.countAll() == 0 ? "ADMIN" : "USER");
        userMapper.insert(user);
        return Result.success(buildAuthData(user));
    }

    @PostMapping("/login")
    public Result<Map<String, Object>> login(@Valid @RequestBody AuthRequest req) {
        String username = req.getUsername() == null ? "" : req.getUsername().trim();
        String password = req.getPassword() == null ? "" : req.getPassword();
        if (username.isEmpty() || password.isEmpty()) {
            return Result.fail("请输入用户名和密码");
        }
        SysUser user = userMapper.selectByUsername(username);
        // 用户不存在和密码错误返回同一句提示，避免别人借此探测哪些用户名已注册
        if (user == null || !passwordHasher.matches(password, user.getPassword())) {
            return Result.fail("用户名或密码错误");
        }
        return Result.success(buildAuthData(user));
    }

    /** 需要携带 Authorization: Bearer <token>，由拦截器校验后把 userId 放进 request 属性 */
    @GetMapping("/me")
    public Result<Map<String, Object>> me(@RequestAttribute("userId") Long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) {
            return Result.fail("用户不存在");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", user.getId());
        data.put("username", user.getUsername());
        data.put("role", user.getRole() == null ? "USER" : user.getRole());
        return Result.success(data);
    }

    private Map<String, Object> buildAuthData(SysUser user) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", jwtUtil.createToken(user.getId(), user.getUsername()));
        data.put("username", user.getUsername());
        data.put("role", user.getRole() == null ? "USER" : user.getRole());
        return data;
    }
}
