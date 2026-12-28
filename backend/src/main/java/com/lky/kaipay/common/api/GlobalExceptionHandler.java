package com.lky.kaipay.common.api;

import com.lky.kaipay.common.observability.FailureDiagnostics;

import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.DatabaseIntegrityClassifier;
import com.lky.kaipay.common.exception.EntityNotFoundException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.IdempotencyConflictException;
import com.lky.kaipay.common.exception.InvalidJournalException;
import com.lky.kaipay.common.exception.InvalidRefundException;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.common.exception.InvalidStateTransitionException;
import com.lky.kaipay.common.exception.UnbalancedJournalException;
import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.exception.DataException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleAccessDenied(HttpServletRequest request) {
        return respond(ErrorCode.FORBIDDEN, "Access denied", request);
    }

    @ExceptionHandler(EntityNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleEntityNotFoundException(EntityNotFoundException ex, HttpServletRequest request) {
        log.warn("Entity not found");
        return respond(ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<ErrorResponse> handleIdempotencyConflictException(IdempotencyConflictException ex, HttpServletRequest request) {
        log.warn("Idempotency conflict");
        return respond(ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<ErrorResponse> handleConflictException(ConflictException ex, HttpServletRequest request) {
        log.warn("Conflict with the current state");
        return respond(ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler(InvalidStateTransitionException.class)
    public ResponseEntity<ErrorResponse> handleInvalidStateTransitionException(InvalidStateTransitionException ex, HttpServletRequest request) {
        log.warn("Invalid state transition");
        return respond(ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRequestException(InvalidRequestException ex, HttpServletRequest request) {
        log.warn("Invalid request");
        return respond(ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler(InvalidRefundException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRefundException(InvalidRefundException ex, HttpServletRequest request) {
        log.warn("Invalid refund request");
        return respond(ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler(UnbalancedJournalException.class)
    public ResponseEntity<ErrorResponse> handleUnbalancedJournalException(UnbalancedJournalException ex, HttpServletRequest request) {
        log.warn("Unbalanced journal");
        return respond(ErrorCode.UNBALANCED_JOURNAL, ex.getMessage(), request);
    }

    @ExceptionHandler(InvalidJournalException.class)
    public ResponseEntity<ErrorResponse> handleInvalidJournalException(InvalidJournalException ex, HttpServletRequest request) {
        log.warn("Invalid journal");
        return respond(ErrorCode.INVALID_JOURNAL, ex.getMessage(), request);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingRequestHeaderException(MissingRequestHeaderException ex, HttpServletRequest request) {
        log.warn("Missing required header: {}", ex.getHeaderName());
        return respond(ErrorCode.MISSING_HEADER, "Missing required header: " + ex.getHeaderName(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(MethodArgumentNotValidException ex, HttpServletRequest request) {
        log.warn("Validation failed: {} errors", ex.getBindingResult().getErrorCount());
        List<ErrorResponse.ValidationError> validationErrors = ex.getBindingResult().getAllErrors().stream()
                .map(error -> {
                    String fieldName = (error instanceof FieldError) ? ((FieldError) error).getField() : error.getObjectName();
                    return new ErrorResponse.ValidationError(fieldName, FieldErrorCode.of(error.getCode()), error.getDefaultMessage());
                })
                .toList();
        return respond(ErrorResponse.of(ErrorCode.VALIDATION_FAILED, "Validation failed for input arguments",
                request.getRequestURI(), validationErrors));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadableRequestBody(HttpMessageNotReadableException ex, HttpServletRequest request) {
        log.warn("Missing or malformed request body");
        return respond(ErrorCode.MALFORMED_REQUEST_BODY, "Request body is missing or malformed", request);
    }

    /** Every {@code @RequestBody} here is JSON. This one came with another type or with none, whatever it contains. */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleUnsupportedBodyType(HttpServletRequest request) {
        log.warn("Unsupported request body type");
        return respond(ErrorCode.UNSUPPORTED_BODY_TYPE, "Send the request body as application/json", request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleRequestArgumentTypeMismatch(MethodArgumentTypeMismatchException ex, HttpServletRequest request) {
        log.warn("Invalid request parameter type");
        return respond(ErrorCode.INVALID_PARAMETER, "Request parameter has an invalid value", request);
    }

    /** For example a trailing slash. Security has already refused every address that no rule names. */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNoResourceFound(HttpServletRequest request) {
        log.warn("No such route");
        return respond(ErrorCode.ROUTE_NOT_FOUND, "There is nothing at this address", request);
    }

    /** Another transaction changed the row first. Hibernate's own exception comes from a flush that no repository translates. */
    @ExceptionHandler({OptimisticLockingFailureException.class, OptimisticLockException.class})
    public ResponseEntity<ErrorResponse> handleLostUpdate(Exception ex, HttpServletRequest request) {
        log.warn("Lost a race with another request: {}", FailureDiagnostics.summary(ex));
        return respond(ErrorCode.CONCURRENT_REQUEST, "Another request changed this at the same moment. Check the result before you try again.", request);
    }

    /** Spring's exception, or one of Hibernate's own from a flush that no repository translates. */
    @ExceptionHandler({DataIntegrityViolationException.class, ConstraintViolationException.class, DataException.class})
    public ResponseEntity<ErrorResponse> handleDataIntegrityViolationException(Exception ex, HttpServletRequest request) {
        if (DatabaseIntegrityClassifier.isUnstorableCharacter(ex)) {
            log.warn("Text with a character that cannot be stored: {}", FailureDiagnostics.summary(ex));
            return respond(ErrorCode.VALIDATION_FAILED, "The request contains a character that cannot be stored, such as NUL", request);
        }
        if (!DatabaseIntegrityClassifier.isIdempotencyConflict(ex)) {
            return handleGenericException(ex, request);
        }
        log.warn("Database idempotency conflict");
        return respond(ErrorCode.CONCURRENT_REQUEST, "This idempotency key is already taken: the request that used it first is still running or has completed. Look for its result before you use a new key.", request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGenericException(Exception ex, HttpServletRequest request) {
        log.error("Unhandled request failure: {}", FailureDiagnostics.summary(ex));
        return respond(ErrorCode.INTERNAL_ERROR, "An unexpected internal server error occurred", request);
    }

    private static ResponseEntity<ErrorResponse> respond(ErrorCode code, String message, HttpServletRequest request) {
        return respond(ErrorResponse.of(code, message, request.getRequestURI()));
    }

    private static ResponseEntity<ErrorResponse> respond(ErrorResponse response) {
        return ResponseEntity.status(response.getCode().status()).body(response);
    }
}
