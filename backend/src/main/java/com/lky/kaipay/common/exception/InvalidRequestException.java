package com.lky.kaipay.common.exception;

public class InvalidRequestException extends BusinessException {
    public InvalidRequestException(ErrorCode code, String message) {
        super(code, message);
    }
}
