package com.lky.kaipay.common.exception;

public class InvalidStateTransitionException extends BusinessException {
    public InvalidStateTransitionException(ErrorCode code, String message) {
        super(code, message);
    }
}
