package com.virtheart.palink.core.exception;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.exception.NotRoleException;
import com.virtheart.palink.core.web.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

/**
 * 全局异常出口：把异常翻译成与成功响应同形状的 {@link Result}，同时保留真实的 HTTP 状态码。
 *
 * <p>HTTP 状态负责"结果类别"（监控、网关、curl 都看得到），body 的 code 与它同值，
 * 前端因此只需要一条解析路径。这里刻意不做"永远返回 200、靠 body 里的 code 区分"，
 * 那会把 HTTP 的语义整个丢掉。
 *
 * <p>兜底的 {@link Exception} 处理器排在本类所有具体处理器之后，作用是把未预料到的异常
 * 记成日志并回 500，而不是把堆栈信息漏给客户端。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result<Void>> handleBizException(BizException e) {
        return body(e.getStatus(), e.getMessage());
    }

    /**
     * Sa-Token 判定未登录（token 缺失、过期、被顶号等）。具体原因不回传前端，
     * 只给统一的"重新登录"信号，避免暴露会话内部状态。
     */
    @ExceptionHandler(NotLoginException.class)
    public ResponseEntity<Result<Void>> handleNotLogin(NotLoginException e) {
        return body(HttpStatus.UNAUTHORIZED.value(), "未登录或登录已失效");
    }

    /**
     * 已登录但角色/权限不足。不把"缺哪个角色"写进响应，免得前端拿它反推系统的角色集合。
     */
    @ExceptionHandler({NotRoleException.class, NotPermissionException.class})
    public ResponseEntity<Result<Void>> handleForbidden(RuntimeException e) {
        return body(HttpStatus.FORBIDDEN.value(), "当前账号没有该操作权限");
    }

    /**
     * Bean Validation 失败，把所有字段的提示拼成一句返回，省去前端逐字段试探。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleValidation(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(this::describe)
                .collect(Collectors.joining("；"));
        return body(HttpStatus.BAD_REQUEST.value(), detail.isEmpty() ? "请求参数不合法" : detail);
    }

    /**
     * 请求体不是合法 JSON 或字段类型对不上。不接的话 Spring 默认会给一个形状完全不同的错误体。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<Void>> handleUnreadable(HttpMessageNotReadableException e) {
        return body(HttpStatus.BAD_REQUEST.value(), "请求体格式不正确");
    }

    /**
     * 路径不存在。显式接它是为了让 404 也保持统一形状。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result<Void>> handleNotFound(NoResourceFoundException e) {
        return body(HttpStatus.NOT_FOUND.value(), "接口不存在");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        return body(HttpStatus.METHOD_NOT_ALLOWED.value(), "请求方法不支持");
    }

    /**
     * 唯一键冲突：注册时的查重存在并发窗口，最终以 uk_username / uk_email / uk_phone 兜底。
     * 捕获它是为了不把 SQL 与索引名写进响应体。
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Result<Void>> handleDataIntegrity(DataIntegrityViolationException e) {
        return body(HttpStatus.CONFLICT.value(), "登录名、邮箱或手机号已被占用");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnexpected(Exception e) {
        log.error("未预期的异常", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR.value(), "服务器内部错误");
    }

    private ResponseEntity<Result<Void>> body(int status, String msg) {
        return ResponseEntity.status(status).body(Result.fail(status, msg));
    }

    private String describe(FieldError error) {
        return error.getField() + " " + error.getDefaultMessage();
    }
}
