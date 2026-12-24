package com.lky.kaipay.integration;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.integration.ReturnUrlService.AdminReturnUrl;
import com.lky.kaipay.integration.ReturnUrlService.ReturnUrlSettings;
import com.lky.kaipay.integration.ReturnUrlService.ReturnUrlView;
import com.lky.kaipay.webhook.callback.CallbackReason;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Browser routes: a merchant's own return address, and an administrator's review of all of them. */
@RestController
class ReturnUrlController {
    private static final String OWN = "/v1/merchant-integration/return-url";
    private static final String ALL = "/v1/admin/return-urls";
    private final ReturnUrlService addresses;

    ReturnUrlController(ReturnUrlService addresses) { this.addresses = addresses; }

    record AddressRequest(String url) {}

    record ReasonRequest(CallbackReason reasonCode) {}

    @GetMapping(OWN)
    ApiResponse<ReturnUrlSettings> settings(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(addresses.settings(merchantId));
    }

    @PostMapping(OWN)
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<ReturnUrlView> request(@RequestHeader("X-Merchant-Id") UUID merchantId, @RequestBody AddressRequest request) {
        return ApiResponse.success(addresses.request(merchantId, request.url()));
    }

    @PostMapping(OWN + "/{id}/withdraw")
    ApiResponse<ReturnUrlView> withdraw(@RequestHeader("X-Merchant-Id") UUID merchantId, @PathVariable UUID id) {
        return ApiResponse.success(addresses.withdraw(merchantId, id));
    }

    @PostMapping(OWN + "/{id}/remove")
    ApiResponse<ReturnUrlView> remove(@RequestHeader("X-Merchant-Id") UUID merchantId, @PathVariable UUID id) {
        return ApiResponse.success(addresses.remove(merchantId, id));
    }

    @GetMapping(ALL)
    ApiResponse<Page<AdminReturnUrl>> all(@RequestParam(required = false) ReturnUrlState state, @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(addresses.page(state, page, size));
    }

    @PostMapping(ALL + "/{id}/approve")
    ApiResponse<AdminReturnUrl> approve(@PathVariable UUID id) { return ApiResponse.success(addresses.approve(id)); }

    @PostMapping(ALL + "/{id}/reject")
    ApiResponse<AdminReturnUrl> reject(@PathVariable UUID id, @RequestBody ReasonRequest request) {
        return ApiResponse.success(addresses.reject(id, request.reasonCode()));
    }

    @PostMapping(ALL + "/{id}/revoke")
    ApiResponse<AdminReturnUrl> revoke(@PathVariable UUID id, @RequestBody ReasonRequest request) {
        return ApiResponse.success(addresses.revoke(id, request.reasonCode()));
    }
}
