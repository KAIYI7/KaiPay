package com.lky.kaipay.integration;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/v1/integrations/payments")
public class IntegrationPaymentController {
    private final IntegrationPaymentService service;
    public IntegrationPaymentController(IntegrationPaymentService service) { this.service = service; }

    @PutMapping("/{reference}")
    public ResponseEntity<?> put(@PathVariable String reference, Authentication authentication, HttpServletRequest request) {
        return IntegrationRequests.safely(() -> {
            UUID id = IntegrationRequests.reference(reference);
            return service.put((IntegrationBinding) authentication.getPrincipal(), id, IntegrationRequests.amount(request));
        });
    }
    @GetMapping("/{reference}")
    public ResponseEntity<?> get(@PathVariable String reference, Authentication authentication, HttpServletRequest request) {
        return IntegrationRequests.safely(() -> {
            IntegrationRequests.noBody(request);
            return service.get((IntegrationBinding) authentication.getPrincipal(), IntegrationRequests.reference(reference));
        });
    }
}
