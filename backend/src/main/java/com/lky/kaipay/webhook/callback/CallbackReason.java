package com.lky.kaipay.webhook.callback;

/** Why an administrator rejected or revoked a callback. The merchant sees it. */
public enum CallbackReason { WRONG_ADDRESS, NOT_RECOGNIZED, SECURITY_CONCERN }
