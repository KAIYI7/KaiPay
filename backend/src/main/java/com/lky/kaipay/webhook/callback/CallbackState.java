package com.lky.kaipay.webhook.callback;

/**
 * A merchant asks (REQUESTED), an administrator decides (APPROVED, REJECTED), and a proven test makes the callback
 * ACTIVATED. The merchant ends it with WITHDRAWN before that and DISABLED after. An administrator ends either with
 * REVOKED, also one that is DISABLED, because the merchant could set it up again. A newer callback ends an
 * ACTIVATED or DISABLED one with REPLACED. V17 refuses every other step.
 */
public enum CallbackState { REQUESTED, APPROVED, REJECTED, WITHDRAWN, ACTIVATED, DISABLED, REVOKED, REPLACED }
