package com.lky.kaipay.integration;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** The strict request and answer format of the machine API, also used for the payer's two routes. */
final class IntegrationRequests {
    private static final ObjectMapper STRICT = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private IntegrationRequests() {}

    static UUID reference(String value) {
        if (!value.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new IntegrationFailure(400, "INVALID_REQUEST");
        return UUID.fromString(value);
    }

    /** Exactly {"amountCents":…,"currency":"MYR"}. */
    static long amount(HttpServletRequest request) {
        if (request.getContentType() == null || !request.getContentType().matches("(?i)application/json(?:;\\s*charset=utf-8)?")
                || request.getContentLengthLong() > 1024) throw new IntegrationFailure(400, "INVALID_REQUEST");
        try {
            byte[] body = request.getInputStream().readNBytes(1025);
            if (body.length > 1024) throw new IntegrationFailure(400, "INVALID_REQUEST");
            var node = STRICT.readTree(body);
            if (node == null || !node.isObject() || node.size() != 2 || !node.has("amountCents") || !node.has("currency")
                    || !node.get("amountCents").isIntegralNumber() || !node.get("amountCents").canConvertToLong()
                    || !node.get("currency").isTextual() || !"MYR".equals(node.get("currency").textValue()))
                throw new IntegrationFailure(400, "INVALID_REQUEST");
            long amount = node.get("amountCents").longValue();
            if (amount < 1 || amount > 1_000_000_000L) throw new IntegrationFailure(400, "INVALID_REQUEST");
            return amount;
        } catch (IOException failure) { throw new IntegrationFailure(400, "INVALID_REQUEST"); }
    }

    static void noBody(HttpServletRequest request) {
        if (request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null)
            throw new IntegrationFailure(400, "INVALID_REQUEST");
    }

    static ResponseEntity<?> safely(Supplier<?> operation) {
        try { return ResponseEntity.ok().header("Cache-Control", "no-store").body(ApiResponse.success(operation.get())); }
        catch (IntegrationFailure failure) { return error(failure.status, failure.code); }
        catch (RuntimeException failure) { return error(503, "TEMPORARILY_UNAVAILABLE"); }
    }

    private static ResponseEntity<?> error(int status, String code) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .body(Map.of("success", false, "status", status, "code", code, "message", IntegrationErrors.message(code)));
    }
}
