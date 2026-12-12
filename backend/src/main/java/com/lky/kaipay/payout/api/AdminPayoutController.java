package com.lky.kaipay.payout.api;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.payout.api.PayoutViews.PayoutItemView;
import com.lky.kaipay.payout.api.PayoutViews.PayoutView;
import com.lky.kaipay.payout.service.PayoutQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Operator view of one explicitly named merchant's simulated payouts, read-only. */
@RestController
@RequestMapping("/v1/admin/payouts")
@RequiredArgsConstructor
public class AdminPayoutController {

    private final PayoutQueryService queries;

    @GetMapping
    public ApiResponse<Page<PayoutView>> payouts(
            @RequestParam(required = false) UUID merchantId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam Map<String, String> parameters) {
        PayoutQueryService.parameters(parameters, Set.of("merchantId", "page", "size"));
        return ApiResponse.success(queries.payouts(merchantId, page, size, true));
    }

    @GetMapping("/{payoutId}")
    public ApiResponse<PayoutView> detail(
            @RequestParam(required = false) UUID merchantId, @PathVariable UUID payoutId,
            @RequestParam Map<String, String> parameters) {
        PayoutQueryService.parameters(parameters, Set.of("merchantId"));
        return ApiResponse.success(queries.detail(merchantId, payoutId, true));
    }

    @GetMapping("/{payoutId}/items")
    public ApiResponse<Page<PayoutItemView>> items(
            @RequestParam(required = false) UUID merchantId, @PathVariable UUID payoutId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam Map<String, String> parameters) {
        PayoutQueryService.parameters(parameters, Set.of("merchantId", "page", "size"));
        return ApiResponse.success(queries.items(merchantId, payoutId, page, size, true));
    }
}
