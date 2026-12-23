package com.lky.kaipay.common.exception;

/** The request is valid but no longer fits the current state of the resource, for example because someone changed it first. */
public class ConflictException extends BusinessException {
    public ConflictException(ErrorCode code, String message) {
        super(code, message);
    }
}
