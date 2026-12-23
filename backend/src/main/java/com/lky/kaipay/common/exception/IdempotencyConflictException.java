package com.lky.kaipay.common.exception;

public class IdempotencyConflictException extends BusinessException {
    public IdempotencyConflictException(ErrorCode code, String message) {
        super(code, message);
    }
}
