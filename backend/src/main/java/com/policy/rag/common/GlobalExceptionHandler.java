package com.policy.rag.common;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常处理（2026-12-23 新增，B2）：
 * 把各 Controller 抛出的异常统一转成 Result {code, msg, data:null}，前端不会只看到 "Request failed with status code 500"。
 *
 * 处理原则：
 *  - 参数/校验/请求格式类错误 → code 400（或 404/405/415），直接给出中文原因；
 *  - 其他 RuntimeException → code 500，返回异常信息（如"问题不能为空"）并记录日志；
 *  - 未知 Exception → code 500，返回通用提示，不把堆栈暴露给前端，详情只写服务端日志。
 * 注意：登录拦截器 AuthInterceptor 自己直接写 HTTP 401 JSON，不经过这里，登录失败行为保持不变。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** @Valid 校验失败（请求体字段不合法） */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Object> handleValid(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(f -> f.getDefaultMessage() == null ? f.getField() + " 不合法" : f.getDefaultMessage())
                .orElse("请求参数不合法");
        log.info("[异常] 参数校验失败：{}", msg);
        return Result.fail(400, msg);
    }

    /** 单个参数校验失败（如 @RequestParam 上加约束） */
    @ExceptionHandler(ConstraintViolationException.class)
    public Result<Object> handleConstraint(ConstraintViolationException e) {
        return Result.fail(400, e.getConstraintViolations().stream()
                .findFirst().map(v -> v.getMessage()).orElse("请求参数不合法"));
    }

    /** 缺少必填查询参数 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result<Object> handleMissingParam(MissingServletRequestParameterException e) {
        return Result.fail(400, "缺少必填参数：" + e.getParameterName());
    }

    /** 参数类型不匹配，例如路径参数该是数字却传了字母 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result<Object> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return Result.fail(400, "参数格式不正确：" + e.getName());
    }

    /** 请求体不是合法 JSON（少引号、括号不配对等） */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Object> handleNotReadable(HttpMessageNotReadableException e) {
        log.info("[异常] 请求体解析失败：{}", e.getMostSpecificCause().getMessage());
        return Result.fail(400, "请求体格式错误，请检查 JSON 写法（引号、逗号、括号）");
    }

    /** 请求方法不对，例如对只支持 POST 的接口发了 GET */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public Result<Object> handleMethod(HttpRequestMethodNotSupportedException e) {
        return Result.fail(405, "接口不支持 " + e.getMethod() + " 请求，请检查请求方法");
    }

    /** Content-Type 不对，例如提交 JSON 却写了 text/plain */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public Result<Object> handleMediaType(HttpMediaTypeNotSupportedException e) {
        return Result.fail(415, "不支持的 Content-Type，请使用 application/json");
    }

    /** 访问了不存在的接口 */
    @ExceptionHandler(NoResourceFoundException.class)
    public Result<Object> handleNotFound(NoResourceFoundException e) {
        return Result.fail(404, "接口不存在：" + e.getResourcePath());
    }

    /** 已登录但角色无权执行（例如普通用户调用 /eval/init、/eval/run） */
    @ExceptionHandler(ForbiddenException.class)
    public Result<Object> handleForbidden(ForbiddenException e) {
        String msg = e.getMessage() == null || e.getMessage().isBlank() ? "无权限执行此操作" : e.getMessage();
        log.warn("[异常] 无权限：{}", msg);
        return Result.fail(403, msg);
    }

    /** 业务层明确的参数/状态错误（如：问题不能为空） */
    @ExceptionHandler(IllegalArgumentException.class)
    public Result<Object> handleBadArgument(IllegalArgumentException e) {
        String msg = e.getMessage() == null || e.getMessage().isBlank() ? "请求参数不合法" : e.getMessage();
        log.info("[异常] 参数不合法：{}", msg);
        return Result.fail(400, msg);
    }

    /** 其他运行时异常：保留原来的中文异常信息，方便定位；对未知异常给通用提示 */
    @ExceptionHandler(RuntimeException.class)
    public Result<Object> handleRuntime(RuntimeException e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) {
            log.error("[异常] 运行时异常", e);
            return Result.fail(500, "服务内部错误，请稍后重试");
        }
        log.warn("[异常] 运行时异常：{}", msg);
        return Result.fail(500, msg);
    }

    /** 兜底：未预料到的受检异常等，不向前端暴露堆栈 */
    @ExceptionHandler(Exception.class)
    public Result<Object> handleOther(Exception e) {
        log.error("[异常] 未处理异常", e);
        return Result.fail(500, "服务内部错误，请稍后重试");
    }
}
