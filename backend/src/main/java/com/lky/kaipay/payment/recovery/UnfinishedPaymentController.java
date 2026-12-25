package com.lky.kaipay.payment.recovery;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.common.api.BoundedPageRequest;
import com.lky.kaipay.security.ResourceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** For administrators, and only to look: nothing here sends an event again. */
@RestController
@RequestMapping("/v1/events/unfinished")
@RequiredArgsConstructor
public class UnfinishedPaymentController {
    private final ResourceAccess access;
    private final UnfinishedPayments payments;

    @GetMapping
    public ResponseEntity<ApiResponse<Page<UnfinishedPayments.UnfinishedPayment>>> list(
            @RequestParam(name = "page", defaultValue = "0") int page, @RequestParam(name = "size", defaultValue = "10") int size) {
        access.admin();
        return ResponseEntity.ok(ApiResponse.success(payments.list(BoundedPageRequest.of(page, size))));
    }
}
