package com.lky.kaipay.webhook.callback;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.webhook.callback.MerchantCallbackService.CallbackSettings;
import com.lky.kaipay.webhook.callback.MerchantCallbackService.CallbackView;
import com.lky.kaipay.webhook.callback.MerchantCallbackService.CreatedSecret;
import com.lky.kaipay.webhook.callback.MerchantCallbackService.TestOutcome;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Browser routes for a merchant's own callback. */
@RestController
@RequestMapping("/v1/merchant-integration/callback")
class MerchantCallbackController {
    private final MerchantCallbackService callbacks;

    MerchantCallbackController(MerchantCallbackService callbacks) { this.callbacks = callbacks; }

    record AddressRequest(String url) {}

    @GetMapping
    ApiResponse<CallbackSettings> settings(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(callbacks.settings(merchantId));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<CallbackView> request(@RequestHeader("X-Merchant-Id") UUID merchantId, @RequestBody AddressRequest request) {
        return ApiResponse.success(callbacks.request(merchantId, request.url()));
    }

    /** The answer carries the secret. It is shown once and cannot be read again. */
    @PostMapping("/secret")
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<CreatedSecret> createSecret(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(callbacks.createSecret(merchantId));
    }

    @PostMapping("/activate")
    ApiResponse<TestOutcome> activate(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(callbacks.activate(merchantId));
    }

    @PostMapping("/test")
    ApiResponse<TestOutcome> test(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(callbacks.test(merchantId));
    }

    @PostMapping("/rotate")
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<CallbackView> rotate(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(callbacks.rotate(merchantId));
    }

    @PostMapping("/withdraw")
    ApiResponse<CallbackView> withdraw(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(callbacks.withdraw(merchantId));
    }

    @PostMapping("/disable")
    ApiResponse<CallbackView> disable(@RequestHeader("X-Merchant-Id") UUID merchantId) {
        return ApiResponse.success(callbacks.disable(merchantId));
    }
}
