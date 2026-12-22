package com.lky.kaipay.integration;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.integration.MerchantIntegrationService.CreatedKey;
import com.lky.kaipay.integration.MerchantIntegrationService.Integration;
import com.lky.kaipay.integration.MerchantIntegrationService.Key;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Browser routes for a merchant's own integration. Not below /v1/integrations, which only machine keys may call. */
@RestController
@RequestMapping("/v1/merchant-integration")
public class MerchantIntegrationController {
    private final MerchantIntegrationService integrations;

    public MerchantIntegrationController(MerchantIntegrationService integrations) { this.integrations = integrations; }

    @GetMapping
    public ApiResponse<Integration> integration(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(integrations.integration(merchantId));
    }

    /** The answer carries the credential. It is shown once and cannot be read again. */
    @PostMapping("/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CreatedKey> createKey(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(integrations.createKey(merchantId));
    }

    @PostMapping("/keys/{keyId}/revoke")
    public ApiResponse<Key> revokeKey(@RequestHeader("X-Merchant-Id") UUID merchantId, @PathVariable String keyId) {
        return ApiResponse.success(integrations.revokeKey(merchantId, keyId));
    }
}
