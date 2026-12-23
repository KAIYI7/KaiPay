package com.lky.kaipay.common.exception;

/** A refusal the caller is told about: a stable code for programs and an English message for people. */
public abstract class BusinessException extends RuntimeException {
    private final ErrorCode code;

    protected BusinessException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
