package com.lky.kaipay.common.exception;

public class InvalidRefundException extends BusinessException {

    public InvalidRefundException(ErrorCode code, String message) {
        super(code, message);
    }
}
