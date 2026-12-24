package com.lky.kaipay.integration;

/**
 * A merchant asks (REQUESTED) and an administrator decides (APPROVED, REJECTED). The merchant ends it with WITHDRAWN
 * before the decision and REMOVED after. An administrator ends an approved one with REVOKED, and approving a newer
 * address ends it with REPLACED. V19 refuses every other step.
 */
public enum ReturnUrlState { REQUESTED, APPROVED, REJECTED, WITHDRAWN, REPLACED, REMOVED, REVOKED }
