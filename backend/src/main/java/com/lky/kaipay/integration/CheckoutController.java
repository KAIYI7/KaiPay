package com.lky.kaipay.integration;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** The merchant's server asks for a link with its API key; the payer uses it with nothing but the link. */
@RestController
public class CheckoutController {
    private final CheckoutService service;
    public CheckoutController(CheckoutService service) { this.service = service; }

    @PutMapping("/v1/integrations/checkouts/{reference}")
    public ResponseEntity<?> open(@PathVariable String reference, Authentication authentication, HttpServletRequest request) {
        return IntegrationRequests.safely(() -> {
            UUID id = IntegrationRequests.reference(reference);
            return service.open((IntegrationBinding) authentication.getPrincipal(), id, IntegrationRequests.amount(request));
        });
    }

    @GetMapping("/v1/checkout")
    public ResponseEntity<?> view(Authentication payer, HttpServletRequest request) {
        return IntegrationRequests.safely(() -> {
            IntegrationRequests.noBody(request);
            return service.view((CheckoutToken) payer.getPrincipal());
        });
    }

    @PostMapping("/v1/checkout/pay")
    public ResponseEntity<?> pay(Authentication payer, HttpServletRequest request) {
        return IntegrationRequests.safely(() -> {
            IntegrationRequests.noBody(request);
            return service.pay((CheckoutToken) payer.getPrincipal());
        });
    }
}
