package com.lky.kaipay.integration;

import java.util.UUID;

/** What a machine credential acts for: one integration ID, always with the same merchant and customer. */
public sealed interface IntegrationBinding permits IntegrationProperties.Binding, IntegrationKeyStore.MerchantBinding {
    UUID integrationId();
    UUID merchantId();
    UUID customerId();
    /** True for a key made in the merchant portal. Only such a binding may belong to a merchant that people can sign in to. */
    boolean merchantManaged();
}
