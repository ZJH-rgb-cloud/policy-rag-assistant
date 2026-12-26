package com.policy.rag.common;

/**
 * 无权限异常（2026-12-26 新增）：
 * 已登录但当前账号角色不允许执行该操作（如普通用户调用 /eval/init、/eval/run），
 * 由 GlobalExceptionHandler 统一转成 code=403 的中文提示。
 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
