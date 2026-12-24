package com.lky.kaipay.webhook.callback;

/** Why an administrator rejected or revoked a callback or a return address. The merchant sees it. */
public enum CallbackReason { WRONG_ADDRESS, NOT_RECOGNIZED, SECURITY_CONCERN }
