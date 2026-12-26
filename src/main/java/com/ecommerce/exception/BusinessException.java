package com.ecommerce.exception;

public class BusinessException extends RuntimeException {
    private Integer code;
    private String errorCode;

    public BusinessException(String message) {
        super(message);
        this.code = 400;
    }

    public BusinessException(Integer code, String message) {
        super(message);
        this.code = code;
    }

    public BusinessException(Integer code, String errorCode, String message) {
        this(code, message);
        this.errorCode = errorCode;
    }

    public BusinessException(String message, Throwable cause) {
        super(message, cause);
        this.code = 400;
    }

    public Integer getCode() {
        return code;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
