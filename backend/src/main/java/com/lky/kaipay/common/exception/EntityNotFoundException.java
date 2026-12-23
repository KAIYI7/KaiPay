package com.lky.kaipay.common.exception;

public class EntityNotFoundException extends BusinessException {
    public EntityNotFoundException(ErrorCode code, String message) {
        super(code, message);
    }
}
