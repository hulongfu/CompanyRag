package com.company.rag.common.exception;

import com.company.rag.common.model.R;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

/**
 * 全局异常处理器
 * 统一处理所有Controller抛出的异常，返回标准格式
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 业务异常处理
     */
    @ExceptionHandler(BizException.class)
    public R<Void> handleBizException(BizException e, HttpServletRequest request) {
        log.warn("业务异常: code={} | path={} | msg={}", 
                e.getCode(), request.getRequestURI(), e.getMessage());
        return R.fail(e.getCode(), e.getMessage());
    }

    /**
     * 参数校验异常
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleValidationException(MethodArgumentNotValidException e) {
        String errors = e.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining("; "));
        log.warn("参数校验失败: {}", errors);
        return R.fail(400, errors);
    }

    /**
     * 文件上传大小超限
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMaxUploadSize(MaxUploadSizeExceededException e) {
        log.warn("文件大小超限: {}", e.getMessage());
        return R.fail(400, "文件大小超过限制");
    }

    /**
     * 非法参数异常处理
     */
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleIllegalArgumentException(IllegalArgumentException e, HttpServletRequest request) {
        log.warn("非法参数：path={} | msg={}", request.getRequestURI(), e.getMessage());
        return R.fail(400, e.getMessage());
    }

    /**
     * 请求体不可解析 / 与声明类型不符（400）。
     *
     * <p>典型场景：接口声明 {@code @RequestBody Map}，客户端却发来数组或字符串。
     * Jackson 抛的是 HttpMessageNotReadableException（IOException 子类），
     * 若不单列会被下面的 RuntimeException 兜底分支转成 500 —— 客户端错误被记成服务端故障。</p>
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleUnreadableBody(HttpMessageNotReadableException e, HttpServletRequest request) {
        log.warn("请求体不可解析：path={} | msg={}", request.getRequestURI(), e.getMessage());
        return R.fail(400, "请求体不是合法 JSON 或与接口声明的字段类型不符");
    }

    /**
     * 缺少必需请求头（400）。
     * 缺 X-Tenant-Id 属客户端请求问题，不能落到兜底分支变成 500，
     * 否则租户 fail-closed 在不同入口表现为 400/500 不一致。
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMissingRequestHeader(MissingRequestHeaderException e, HttpServletRequest request) {
        log.warn("缺少必需请求头：path={} | header={}", request.getRequestURI(), e.getHeaderName());
        return R.fail(400, "缺少必需请求头：" + e.getHeaderName());
    }

    /**
     * 路径不存在（404）。
     * 未匹配到任何 Controller 的请求会抛 NoResourceFoundException，
     * 若不单独处理会被兜底分支转成 500，掩盖真实的“路径写错”。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public R<Void> handleNoResourceFound(NoResourceFoundException e, HttpServletRequest request) {
        log.warn("路径不存在：path={}", request.getRequestURI());
        return R.fail(404, "请求的路径不存在：" + request.getRequestURI());
    }

    /**
     * 处理 Spring Security 认证异常（401）
     */
    @ExceptionHandler(AuthenticationException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public R<Void> handleAuthenticationException(AuthenticationException e) {
        return R.fail(401, "认证失败：" + e.getMessage());
    }

    /**
     * 处理 Spring Security 授权异常（403）
     */
    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public R<Void> handleAccessDeniedException(AccessDeniedException e) {
        return R.fail(403, "权限不足：" + e.getMessage());
    }

    /**
     * 运行时异常
     */
    @ExceptionHandler(RuntimeException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public R<Void> handleRuntimeException(RuntimeException e, HttpServletRequest request) {
        log.error("运行时异常: path={} | msg={}", request.getRequestURI(), e.getMessage(), e);
        return R.fail(500, "系统繁忙，请稍后重试");
    }

    /**
     * 兜底异常处理
     */
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public R<Void> handleException(Exception e, HttpServletRequest request) {
        log.error("系统异常: path={} | msg={}", request.getRequestURI(), e.getMessage(), e);
        return R.fail(500, "系统异常，请联系管理员");
    }
}
