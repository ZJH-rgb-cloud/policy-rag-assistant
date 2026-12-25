package com.policy.rag.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 注册 / 登录请求体：{ "username": "...", "password": "..." }
 * 2026-12-23 B2：加 @NotBlank 校验（格式/长度规则仍由 AuthController 判断并返回中文提示）
 */
@Data
public class AuthRequest {
    @NotBlank(message = "请输入用户名和密码")
    private String username;

    @NotBlank(message = "请输入用户名和密码")
    private String password;
}
