package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.V2ErrorBody;
import com.ecommerce.exception.V2ApiException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * v2 专用错误映射，作用域限定在 controller.v2 包内。
 * 旧接口继续由 GlobalExceptionHandler 处理，表达保持不变。
 * 业务 Outcome 由控制器按提交后的状态映射 HTTP；这里只处理异常路径。
 */
@Slf4j
@RestControllerAdvice(basePackages = "com.ecommerce.controller.v2")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class V2AgentExceptionHandler {

    @ExceptionHandler(V2ApiException.class)
    public ResponseEntity<ApiResponse<Object>> handleV2(V2ApiException ex) {
        log.warn("v2 business error: status={}, errorCode={}", ex.getStatus(), ex.getErrorCode());
        return build(ex.getStatus(), ex.getMessage(), ex.getErrorCode(), ex.isRetryable(), ex.getExtra());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Object>> handleValidation(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining(", "));
        return build(400, "参数校验失败: " + message, "INVALID_ARGUMENT", false, null);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class,
            MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ApiResponse<Object>> handleBadRequest(Exception ex) {
        log.warn("v2 bad request: {}", ex.getClass().getSimpleName());
        return build(400, "请求格式不正确", "INVALID_ARGUMENT", false, null);
    }

    @ExceptionHandler(PessimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Object>> handleLockConflict(PessimisticLockingFailureException ex) {
        log.warn("v2 lock conflict: {}", ex.getClass().getSimpleName());
        return build(409, "当前操作发生冲突，请稍后核实结果", "LOCK_CONFLICT", false, null);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Object>> handleIntegrity(DataIntegrityViolationException ex) {
        log.warn("v2 data integrity conflict: {}", ex.getMostSpecificCause().getClass().getSimpleName());
        return build(409, "数据状态已变化，请重新读取后重试", "LOCK_CONFLICT", false, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Object>> handleUnexpected(Exception ex) {
        // 只输出最小错误与 traceId，调用方按原 token 或原资源核实结果。
        log.error("v2 unexpected error, traceId={}", MDC.get("traceId"), ex);
        return build(500, "服务暂时不可用，请核实结果后再操作", "INTERNAL_ERROR", false, null);
    }

    private ResponseEntity<ApiResponse<Object>> build(int status, String message, String errorCode,
                                                      boolean retryable, Map<String, Object> extra) {
        ApiResponse<Object> body = ApiResponse.fail(status, message,
                V2ErrorBody.data(errorCode, retryable, MDC.get("traceId"), extra));
        return ResponseEntity.status(status).body(body);
    }
}
