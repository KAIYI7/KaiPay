package com.lky.experimental.bridge;

import static com.lky.experimental.bridge.Model.*;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Every route of watch mode. There is no page, no review and no confirmation: the integration client shows the counts. */
@RestController @ConditionalOnProperty(name = "bridge.enabled", havingValue = "true") @Conditional(WatchMode.On.class)
class WatchController {
    private final AmountWatchService service;
    WatchController(AmountWatchService service) { this.service = service; }

    @PutMapping("/api/integrations/watches/{reference}")
    ResponseEntity<WatchView> put(@PathVariable UUID reference, @RequestBody IntegrationCreate input) {
        IntegrationController.validate(input);
        AmountWatchService.WatchPut result = service.put(reference, input.amountMinor());
        return ResponseEntity.status(result.created() ? 201 : 200).body(result.watch());
    }
    @GetMapping("/api/integrations/watches/{reference}") WatchView get(@PathVariable UUID reference) { return service.get(reference); }
    @PostMapping("/api/notification-candidates") Observation notification(@RequestBody NotificationInput event) { return service.ingest(event.candidate()); }
    @PostMapping("/api/notification-candidates/{id}/invalidate") Observation invalidate(@PathVariable UUID id, @RequestBody Invalidation input) {
        return service.invalidate(id, input);
    }
    @GetMapping("/api/health") BridgeController.OperationalHealth health() { return BridgeController.sampleHealth(); }
}
