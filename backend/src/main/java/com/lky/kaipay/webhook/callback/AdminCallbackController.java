package com.lky.kaipay.webhook.callback;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.webhook.callback.CallbackReviewService.AdminCallback;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Administrator review of the addresses that merchants ask KaiPay to send events to. */
@RestController
@RequestMapping("/v1/admin/callbacks")
class AdminCallbackController {
    private final CallbackReviewService reviews;

    AdminCallbackController(CallbackReviewService reviews) { this.reviews = reviews; }

    record ReasonRequest(CallbackReason reasonCode) {}

    @GetMapping
    ApiResponse<Page<AdminCallback>> callbacks(@RequestParam(required = false) CallbackState state, @RequestParam(defaultValue = "0") int page,
                                               @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(reviews.callbacks(state, page, size));
    }

    @PostMapping("/{id}/approve")
    ApiResponse<AdminCallback> approve(@PathVariable UUID id) { return ApiResponse.success(reviews.approve(id)); }

    @PostMapping("/{id}/reject")
    ApiResponse<AdminCallback> reject(@PathVariable UUID id, @RequestBody ReasonRequest request) {
        return ApiResponse.success(reviews.reject(id, request.reasonCode()));
    }

    @PostMapping("/{id}/revoke")
    ApiResponse<AdminCallback> revoke(@PathVariable UUID id, @RequestBody ReasonRequest request) {
        return ApiResponse.success(reviews.revoke(id, request.reasonCode()));
    }
}
