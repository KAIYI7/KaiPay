package com.lky.kaipay.common.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.lky.kaipay.common.exception.ErrorCode;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.time.Instant;
import java.util.List;

/** The browser API's error body. It can only be made from a code, which also decides the HTTP status. */
@Getter
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ErrorResponse {
    private final int status;
    private final String error;
    private final ErrorCode code;
    private final String message;
    private final String path;
    private final Instant timestamp;
    private final List<ValidationError> validationErrors;

    public static ErrorResponse of(ErrorCode code, String message, String path) {
        return of(code, message, path, null);
    }

    public static ErrorResponse of(ErrorCode code, String message, String path, List<ValidationError> validationErrors) {
        return new ErrorResponse(code.status().value(), code.status().getReasonPhrase(), code, message, path, Instant.now(),
                validationErrors);
    }

    public record ValidationError(String field, FieldErrorCode code, String message) {}
}
