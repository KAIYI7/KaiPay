package com.lky.kaipay.webhook.callback;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.exception.ConflictException;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.security.ResourceAccess;
import com.lky.kaipay.webhook.callback.CallbackStore.Account;
import com.lky.kaipay.webhook.callback.CallbackStore.Callback;
import com.lky.kaipay.webhook.delivery.LocalWebhookOrigins;
import com.lky.kaipay.webhook.delivery.LocalWebhookTransport;
import com.lky.kaipay.webhook.delivery.PortalWebhookSecrets;
import com.lky.kaipay.webhook.delivery.WebhookResult;
import com.lky.kaipay.webhook.delivery.WebhookSigner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * A merchant user sets up the merchant's callback. An administrator approves the address (see
 * {@link CallbackReviewService}); this class never sends an event to one that isn't approved. The callback becomes
 * active only when the receiver has proven that it has the signing secret.
 */
@Service
public class MerchantCallbackService {
    private static final Logger LOG = LoggerFactory.getLogger(MerchantCallbackService.class);
    private static final int LISTED_TESTS = 5;

    private final ResourceAccess access;
    private final CallbackStore store;
    private final LocalWebhookOrigins origins;
    private final PortalWebhookSecrets secrets;
    private final LocalWebhookTransport transport;
    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final SecureRandom random = new SecureRandom();

    MerchantCallbackService(ResourceAccess access, CallbackStore store, LocalWebhookOrigins origins, PortalWebhookSecrets secrets,
                            LocalWebhookTransport transport, ObjectMapper mapper, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.access = access;
        this.store = store;
        this.origins = origins;
        this.secrets = secrets;
        this.transport = transport;
        this.mapper = mapper;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        // What another request committed must be visible after waiting for its lock.
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** Without the names of administrators. rotation is true for a new secret for an address that was already approved. */
    public record CallbackView(UUID id, String url, CallbackState state, boolean rotation, UUID keyId, Account requestedBy,
                               Instant requestedAt, CallbackReason reasonCode) {
        static CallbackView of(Callback callback) {
            return callback == null ? null : new CallbackView(callback.id(), callback.url(), callback.state(), callback.rotates() != null,
                    callback.keyId(), callback.requestedBy(), callback.requestedAt(), callback.reasonCode());
        }
    }

    /** result is UNKNOWN when KaiPay stopped before it could note one. */
    public record TestView(UUID eventId, UUID keyId, Instant startedAt, String result, Integer httpStatus, boolean proven) {}

    /**
     * enabled says whether this installation sends callbacks at all, and allowedOrigins where to. active is the callback
     * in use, latest the newest request in any state, and rotatableUrl the address that rotate would continue with now.
     */
    public record CallbackSettings(boolean enabled, boolean operatorManaged, List<String> allowedOrigins, CallbackView active,
                                   CallbackView latest, String rotatableUrl, List<TestView> tests) {}

    /** The only answer that ever carries the secret: 32 bytes as unpadded base64url. */
    public record CreatedSecret(UUID keyId, String secret) {
        @Override public String toString() { return "CreatedSecret[redacted]"; }
    }

    public record TestOutcome(TestView test, boolean activated) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CallbackSettings settings(UUID merchantId) {
        access.merchant(merchantId);
        boolean operatorManaged = store.operatorManaged(merchantId);
        return new CallbackSettings(origins.enabled(), operatorManaged, origins.list(), CallbackView.of(store.active(merchantId).orElse(null)),
                CallbackView.of(store.latest(merchantId).orElse(null)),
                origins.enabled() && !operatorManaged && store.open(merchantId).isEmpty()
                        ? store.rotatable(merchantId).filter(this::allowed).map(Callback::url).orElse(null) : null,
                tests("r.merchant_id = ?", merchantId));
    }

    public CallbackView request(UUID merchantId, String url) {
        return change(merchantId, "requested", () -> {
            requireUsable(merchantId);
            try { origins.endpoint(url); }
            catch (IllegalArgumentException refused) {
                throw new InvalidRequestException(ErrorCode.CALLBACK_ADDRESS_NOT_ALLOWED, "url must be one of " + String.join(", ", origins.list())
                        + " followed by a path of letters, digits, '_', '-' and '/'");
            }
            requireNoneOpen(merchantId);
            // After an administrator revoked its new secret, the address in use needs a new review, so it can be asked for.
            if (store.active(merchantId).filter(active -> active.url().equals(url)).isPresent() && store.rotatable(merchantId).isPresent()) {
                throw new ConflictException(ErrorCode.CALLBACK_ALREADY_ACTIVE, "This address is already active. Create a new secret for it instead");
            }
            return store.insert(merchantId, url, null, user());
        });
    }

    /** A new secret for the address in use, or for one the merchant disabled. The old secret stays in use until activation. */
    public CallbackView rotate(UUID merchantId) {
        return change(merchantId, "rotation started", () -> {
            requireUsable(merchantId);
            requireNoneOpen(merchantId);
            Callback current = store.rotatable(merchantId).orElseThrow(() ->
                    new ConflictException(ErrorCode.CALLBACK_NOTHING_TO_ROTATE, "There is no approved address to continue with. Request one"));
            requireAllowed(current);
            return store.insert(merchantId, current.url(), current.id(), user());
        });
    }

    /** Again if the last one is lost: that makes a new key, and tests with the old one no longer count. */
    public CreatedSecret createSecret(UUID merchantId) {
        UUID keyId = UUID.randomUUID();
        String reference = change(merchantId, "secret created", () -> {
            requireUsable(merchantId);
            Callback approved = approved(merchantId);
            requireAllowed(approved);
            store.setKey(approved, keyId, secrets.reference(keyId));
            return store.get(approved.id());
        }, Callback::secretRef);
        byte[] secret = secrets.secret(merchantId, keyId, reference);
        try { return new CreatedSecret(keyId, Base64.getUrlEncoder().withoutPadding().encodeToString(secret)); }
        finally { Arrays.fill(secret, (byte) 0); }
    }

    public CallbackView withdraw(UUID merchantId) {
        return change(merchantId, "withdrawn", () -> {
            Callback open = store.open(merchantId).orElseThrow(() -> new ConflictException(ErrorCode.CALLBACK_NONE_OPEN, "There is no open callback request"));
            store.end(open, CallbackState.WITHDRAWN, user(), null);
            return store.get(open.id());
        });
    }

    /** Works while callbacks are switched off, so an address can't come back when they are turned on again. */
    public CallbackView disable(UUID merchantId) {
        return change(merchantId, "disabled", () -> {
            Callback active = store.active(merchantId).orElseThrow(() -> new ConflictException(ErrorCode.CALLBACK_NONE_ACTIVE, "There is no active callback"));
            store.end(active, CallbackState.DISABLED, user(), null);
            return store.get(active.id());
        });
    }

    /** Tests the approved address and, if the receiver proves that it has the secret, makes it the active callback. */
    public TestOutcome activate(UUID merchantId) { return run(merchantId, true); }

    /** Tests the active callback. Changes nothing else. */
    public TestOutcome test(UUID merchantId) { return run(merchantId, false); }

    /** activeId is the callback in use when the test started, or null. */
    private record Test(Callback target, UUID activeId, UUID eventId, UUID user) {}

    // Three steps, because no database connection may be held while a receiver takes its time.
    private TestOutcome run(UUID merchantId, boolean activation) {
        Test test = transactions.execute(status -> start(merchantId, activation));
        Callback target = test.target();
        String challenge = HexFormat.of().formatHex(randomBytes(16));
        byte[] body = body(test.eventId(), merchantId, challenge);
        LocalWebhookTransport.Answer answer;
        boolean proven;
        byte[] secret = secrets.secret(merchantId, target.keyId(), target.secretRef());
        try {
            answer = transport.post(target.url(), test.eventId(), test.eventId(), body,
                    WebhookSigner.sign(secret, target.keyId(), Instant.now().getEpochSecond(), body));
            proven = answer.result() == WebhookResult.ACCEPTED && answer.proof() != null && MessageDigest.isEqual(
                    WebhookSigner.proof(secret, target.keyId(), challenge).getBytes(StandardCharsets.US_ASCII),
                    answer.proof().getBytes(StandardCharsets.UTF_8));
        } finally { Arrays.fill(secret, (byte) 0); }
        return transactions.execute(status -> finish(test, answer, proven, activation));
    }

    private Test start(UUID merchantId, boolean activation) {
        access.merchant(merchantId);
        requireActive(store.lockMerchant(merchantId));
        requireUsable(merchantId);
        Callback target = activation ? approved(merchantId)
                : store.active(merchantId).orElseThrow(() -> new ConflictException(ErrorCode.CALLBACK_NONE_ACTIVE, "There is no active callback"));
        requireAllowed(target);
        if (target.keyId() == null) throw new ConflictException(ErrorCode.CALLBACK_SECRET_MISSING, "Create the signing secret first");
        if (!secrets.reference(target.keyId()).equals(target.secretRef())) {
            throw new ConflictException(ErrorCode.CALLBACK_SECRET_UNUSABLE, "The signing secret no longer works, because the operator changed the master key. Create a new secret");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM merchant_webhook_tests t JOIN merchant_webhook_requests r ON r.id = t.request_id
                                WHERE r.merchant_id = ? AND (t.started_at > statement_timestamp() - interval '10 seconds'
                                   OR t.result = 'STARTED' AND t.started_at > statement_timestamp() - interval '30 seconds'))
                """, Boolean.class, merchantId))) {
            throw new ConflictException(ErrorCode.CALLBACK_TEST_TOO_SOON, "Wait ten seconds between two tests");
        }
        UUID event = UUID.randomUUID();
        jdbc.update("INSERT INTO merchant_webhook_tests (id, request_id, key_id, started_by, started_at, result) "
                + "VALUES (?, ?, ?, ?, statement_timestamp(), 'STARTED')", event, target.id(), target.keyId(), user());
        return new Test(target, activeId(merchantId), event, user());
    }

    /**
     * Records the result in any case. Activates only what was tested, and only if nothing changed meanwhile: the same
     * request, still approved, with the same key, and the same callback in use. A callback disabled during the test stays off.
     */
    private TestOutcome finish(Test test, LocalWebhookTransport.Answer answer, boolean proven, boolean activation) {
        Callback target = test.target();
        boolean merchantActive = store.lockMerchant(target.merchantId()) == MerchantStatus.ACTIVE;
        jdbc.update("""
                UPDATE merchant_webhook_tests SET result = ?, http_status = ?, proven = ?,
                       completed_at = greatest(statement_timestamp(), started_at) WHERE id = ? AND result = 'STARTED'
                """, answer.result().name(), answer.status(), proven, test.eventId());
        Callback now = store.get(target.id());
        boolean activated = activation && proven && merchantActive && now.state() == CallbackState.APPROVED
                && target.keyId().equals(now.keyId())
                && Objects.equals(test.activeId(), activeId(target.merchantId())) && !store.operatorManaged(target.merchantId());
        if (activated) {
            store.current(target.merchantId()).ifPresent(previous -> store.end(previous, CallbackState.REPLACED, test.user(), null));
            store.activate(now, origins.endpoint(now.url()).getRawPath(), test.user());
        }
        LOG.info("Callback test finished callbackId={} merchantId={} actorId={} result={} proven={} activated={}",
                target.id(), target.merchantId(), test.user(), answer.result(), proven, activated);
        return new TestOutcome(tests("t.id = ?", test.eventId()).getFirst(), activated);
    }

    private byte[] body(UUID eventId, UUID merchantId, String challenge) {
        var body = mapper.createObjectNode();
        body.put("id", eventId.toString()).put("type", "webhook.test").put("version", 1)
                .put("occurred_at", Instant.now().toString()).put("merchant_id", merchantId.toString());
        body.putObject("data").put("challenge", challenge);
        try { return mapper.writeValueAsBytes(body); }
        catch (JsonProcessingException impossible) { throw new IllegalStateException("Webhook test serialization failed"); }
    }

    private CallbackView change(UUID merchantId, String what, Supplier<Callback> work) {
        return change(merchantId, what, work, CallbackView::of);
    }

    private <T> T change(UUID merchantId, String what, Supplier<Callback> work, java.util.function.Function<Callback, T> result) {
        return transactions.execute(status -> {
            access.merchant(merchantId);
            requireActive(store.lockMerchant(merchantId));
            Callback changed = work.get();
            LOG.info("Callback {} callbackId={} merchantId={} actorId={}", what, changed.id(), merchantId, user());
            return result.apply(changed);
        });
    }

    private Callback approved(UUID merchantId) {
        return store.open(merchantId).filter(open -> open.state() == CallbackState.APPROVED)
                .orElseThrow(() -> new ConflictException(ErrorCode.CALLBACK_NONE_APPROVED, "There is no approved callback request"));
    }

    private UUID activeId(UUID merchantId) { return store.active(merchantId).map(Callback::id).orElse(null); }

    private void requireUsable(UUID merchantId) {
        if (!origins.enabled()) throw new ConflictException(ErrorCode.CALLBACKS_SWITCHED_OFF, "Callbacks are switched off in this KaiPay installation");
        if (store.operatorManaged(merchantId)) throw new ConflictException(ErrorCode.CALLBACK_OPERATOR_MANAGED, "An operator manages this merchant's callback");
    }

    private void requireNoneOpen(UUID merchantId) {
        if (store.open(merchantId).isPresent()) throw new ConflictException(ErrorCode.CALLBACK_ALREADY_OPEN, "There is already an open callback request. Withdraw it first");
    }

    private void requireAllowed(Callback callback) {
        if (!allowed(callback)) throw new ConflictException(ErrorCode.CALLBACK_ADDRESS_WITHDRAWN, "The operator no longer allows this address. Request another one");
    }

    private boolean allowed(Callback callback) {
        try { origins.endpoint(callback.url()); return true; }
        catch (IllegalArgumentException refused) { return false; }
    }

    private static void requireActive(MerchantStatus status) {
        if (status != MerchantStatus.ACTIVE) throw new ConflictException(ErrorCode.MERCHANT_NOT_ACTIVE, "The merchant is not active");
    }

    private UUID user() { return access.principal().id(); }

    private byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        random.nextBytes(bytes);
        return bytes;
    }

    private List<TestView> tests(String condition, UUID value) {
        return jdbc.query("""
                SELECT t.id, t.key_id, t.started_at, t.http_status, t.proven, CASE WHEN t.result = 'STARTED'
                       AND t.started_at <= statement_timestamp() - interval '30 seconds' THEN 'UNKNOWN' ELSE t.result END AS result
                  FROM merchant_webhook_tests t JOIN merchant_webhook_requests r ON r.id = t.request_id
                 WHERE\s""" + condition + " ORDER BY t.started_at DESC, t.id LIMIT " + LISTED_TESTS,
                (row, index) -> new TestView(row.getObject("id", UUID.class), row.getObject("key_id", UUID.class), CallbackStore.instant(row, "started_at"),
                        row.getString("result"), row.getObject("http_status", Integer.class), row.getBoolean("proven")), value);
    }
}
