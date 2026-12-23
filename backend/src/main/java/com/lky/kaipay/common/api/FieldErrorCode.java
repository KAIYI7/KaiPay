package com.lky.kaipay.common.api;

/** The stable codes of single fields in a VALIDATION_FAILED error, by the kind of rule that failed. See docs/error-codes.md. */
public enum FieldErrorCode {
    REQUIRED,
    TOO_LONG,
    INVALID_FORMAT,
    NOT_POSITIVE,
    NOT_CONFIRMED,
    /** A rule without a code of its own. A test keeps every rule in use from ending up here. */
    INVALID;

    /** @param constraint the simple name of the Bean Validation annotation, as Spring reports it */
    static FieldErrorCode of(String constraint) {
        return switch (constraint == null ? "" : constraint) {
            case "NotNull", "NotBlank" -> REQUIRED;
            case "Size" -> TOO_LONG;
            case "Pattern" -> INVALID_FORMAT;
            case "Positive" -> NOT_POSITIVE;
            case "AssertTrue" -> NOT_CONFIRMED;
            default -> INVALID;
        };
    }
}
