package com.lky.kaipay.sharedstate;

/** Redis could not answer. Says nothing about the user or the payment, so it must never become a 401 or a 500. */
public class SharedStateUnavailableException extends RuntimeException {
    SharedStateUnavailableException(String reason, Throwable cause) { super(reason, cause); }
}
