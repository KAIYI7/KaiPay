package com.lky.kaipay.payout.api;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.payout.api.PayoutViews.PayoutItemView;
import com.lky.kaipay.payout.api.PayoutViews.PayoutView;
import com.lky.kaipay.payout.service.PayoutQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A merchant's own simulated payouts, read-only. */
@RestController
@RequestMapping("/v1/payouts")
@RequiredArgsConstructor
public class PayoutController {

    private final PayoutQueryService queries;

    @GetMapping
    public ApiResponse<Page<PayoutView>> payouts(
            @RequestHeader(value = "X-Merchant-Id", required = false) UUID merchantId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam Map<String, String> parameters) {
        PayoutQueryService.parameters(parameters, Set.of("page", "size"));
        return ApiResponse.success(queries.payouts(merchantId, page, size, false));
    }

    @GetMapping("/{payoutId}")
    public ApiResponse<PayoutView> detail(
            @RequestHeader(value = "X-Merchant-Id", required = false) UUID merchantId, @PathVariable UUID payoutId,
            @RequestParam Map<String, String> parameters) {
        PayoutQueryService.parameters(parameters, Set.of());
        return ApiResponse.success(queries.detail(merchantId, payoutId, false));
    }

    @GetMapping("/{payoutId}/items")
    public ApiResponse<Page<PayoutItemView>> items(
            @RequestHeader(value = "X-Merchant-Id", required = false) UUID merchantId, @PathVariable UUID payoutId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam Map<String, String> parameters) {
        PayoutQueryService.parameters(parameters, Set.of("page", "size"));
        return ApiResponse.success(queries.items(merchantId, payoutId, page, size, false));
    }
}
