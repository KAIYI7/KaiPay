package com.lky.kaipay.ledger.repository;

import java.util.UUID;

/** A merchant-owned account's id with its merchant's id. */
public record MerchantAccountRef(UUID accountId, UUID merchantId) {
}
