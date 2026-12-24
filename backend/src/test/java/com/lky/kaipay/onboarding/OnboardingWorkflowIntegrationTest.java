package com.lky.kaipay.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The workflow through HTTP: which moves are possible, who must decide, and what an approval creates. */
class OnboardingWorkflowIntegrationTest extends AbstractOnboardingIntegrationTest {

    private static final List<String> STATUSES = List.of("SUBMITTED", "IN_REVIEW", "PENDING_APPROVAL", "CHANGES_REQUESTED",
            "APPROVED", "REJECTED", "WITHDRAWN");
    private static final Map<String, List<String>> ALLOWED = Map.of(
            "SUBMITTED", List.of("IN_REVIEW", "REJECTED", "WITHDRAWN"),
            "IN_REVIEW", List.of("PENDING_APPROVAL", "CHANGES_REQUESTED", "REJECTED"),
            "PENDING_APPROVAL", List.of("APPROVED", "CHANGES_REQUESTED", "REJECTED"),
            "CHANGES_REQUESTED", List.of("SUBMITTED", "REJECTED", "WITHDRAWN"));

    @Autowired private MerchantLifecycleService merchants;

    private JsonNode memberships(User user) {
        return data(get("/v1/auth/me", user)).path("merchants");
    }

    private Seen applicationIn(String status) {
        return switch (status) {
            case "SUBMITTED" -> submit(applicant, MATCHING);
            case "IN_REVIEW" -> seen(decide("start-review", applicationIn("SUBMITTED"), null, firstAdmin));
            case "PENDING_APPROVAL" -> seen(decide("recommend", applicationIn("IN_REVIEW"), null, firstAdmin));
            case "CHANGES_REQUESTED" -> seen(decide("request-changes", applicationIn("IN_REVIEW"), "LEGAL_NAME_UNCLEAR", firstAdmin));
            case "APPROVED" -> seen(decide("approve", applicationIn("PENDING_APPROVAL"), null, secondAdmin));
            case "REJECTED" -> seen(decide("reject", applicationIn("SUBMITTED"), "BUSINESS_NOT_SUPPORTED", firstAdmin));
            case "WITHDRAWN" -> seen(withdraw(applicationIn("SUBMITTED"), applicant));
            default -> throw new IllegalArgumentException(status);
        };
    }

    /** The one action that leads to a status, taken by someone who may take it. */
    private ResponseEntity<String> moveTo(String status, Seen application) {
        return switch (status) {
            case "SUBMITTED" -> resubmit(application, MATCHING, applicant);
            case "WITHDRAWN" -> withdraw(application, applicant);
            case "IN_REVIEW" -> decide("start-review", application, null, secondAdmin);
            case "PENDING_APPROVAL" -> decide("recommend", application, null, secondAdmin);
            case "CHANGES_REQUESTED" -> decide("request-changes", application, "BUSINESS_DETAILS_UNCLEAR", secondAdmin);
            case "REJECTED" -> decide("reject", application, "DUPLICATE_APPLICATION", secondAdmin);
            case "APPROVED" -> decide("approve", application, null, secondAdmin);
            default -> throw new IllegalArgumentException(status);
        };
    }

    @Test
    void anApplicationBecomesAUsableMerchantOnlyAtItsApproval() {
        long merchantsBefore = count("merchants");
        long customersBefore = count("customers");
        Seen pending = recommended(applicant, MATCHING);

        assertThat(count("merchants")).isEqualTo(merchantsBefore);
        assertThat(count("customers")).isEqualTo(customersBefore);
        assertThat(memberships(applicant)).isEmpty();
        assertThat(pay(applicant, pending.id().toString(), UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(403);

        JsonNode approved = data(decide("approve", pending, null, secondAdmin));
        String merchant = approved.path("merchantId").asText();
        assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForMap("SELECT name, status FROM merchants WHERE id = ?::uuid", merchant))
                .containsEntry("name", NAME).containsEntry("status", "ACTIVE");
        assertThat(jdbc.queryForList("SELECT from_status, to_status, actor, reason_code FROM merchant_status_events WHERE merchant_id = ?::uuid", merchant))
                .singleElement().satisfies(event -> assertThat(event).containsEntry("from_status", null).containsEntry("to_status", "ACTIVE")
                        .containsEntry("actor", secondAdmin.id().toString()).containsEntry("reason_code", "ONBOARDING_APPROVED"));
        assertThat(history(pending.id())).containsExactly("1 null>SUBMITTED null MATCH " + applicant.id(),
                "2 SUBMITTED>IN_REVIEW null null " + firstAdmin.id(), "3 IN_REVIEW>PENDING_APPROVAL null null " + firstAdmin.id(),
                "4 PENDING_APPROVAL>APPROVED null null " + secondAdmin.id());

        // The applicant's existing session can use the merchant at once, with the customer that comes with it.
        JsonNode own = data(get(OWN + "/" + pending.id(), applicant));
        assertThat(own.path("merchantId").asText()).isEqualTo(merchant);
        assertThat(memberships(applicant)).singleElement().satisfies(membership -> {
            assertThat(membership.path("id").asText()).isEqualTo(merchant);
            assertThat(membership.path("name").asText()).isEqualTo(NAME);
            assertThat(membership.path("customer").path("name").asText()).isEqualTo("Demo Customer");
        });
        String customer = memberships(applicant).get(0).path("customer").path("id").asText();
        assertThat(customer).isEqualTo(own.path("customerId").asText());
        assertThat(pay(applicant, merchant, customer).getStatusCode().value()).isEqualTo(201);

        // Nobody else gained access, the administrators included.
        assertThat(count("demo_merchant_memberships")).isEqualTo(1);
        assertThat(pay(secondAdmin, merchant, customer).getStatusCode().value()).isEqualTo(403);
        assertThat(pay(user("MERCHANT"), merchant, customer).getStatusCode().value()).isEqualTo(403);
    }

    @ParameterizedTest
    @CsvSource({"SUBMITTED,IN_REVIEW", "SUBMITTED,REJECTED", "SUBMITTED,WITHDRAWN",
            "IN_REVIEW,PENDING_APPROVAL", "IN_REVIEW,CHANGES_REQUESTED", "IN_REVIEW,REJECTED",
            "PENDING_APPROVAL,APPROVED", "PENDING_APPROVAL,CHANGES_REQUESTED", "PENDING_APPROVAL,REJECTED",
            "CHANGES_REQUESTED,SUBMITTED", "CHANGES_REQUESTED,REJECTED", "CHANGES_REQUESTED,WITHDRAWN"})
    void everyAllowedMoveChangesTheStatusOnceAndAddsOneEvent(String from, String to) {
        Seen before = applicationIn(from);
        List<String> history = history(before.id());

        JsonNode after = data(moveTo(to, before));

        assertThat(after.path("status").asText()).isEqualTo(to);
        assertThat(after.path("version").asInt()).isEqualTo(before.version() + 1);
        User actor = List.of("SUBMITTED", "WITHDRAWN").contains(to) ? applicant : secondAdmin;
        assertThat(history(before.id())).hasSize(history.size() + 1).startsWith(history.toArray(String[]::new))
                .last().asString().startsWith(before.version() + 1 + " " + from + ">" + to + " ").endsWith(" " + actor.id());
        var row = jdbc.queryForMap("SELECT * FROM merchant_applications WHERE id = ?", before.id());
        assertThat(row).containsEntry("status", to);
        // A returned or rejected application keeps no recommendation, and a reason belongs to the current status only.
        assertThat(row.get("recommended_by") != null).isEqualTo(List.of("PENDING_APPROVAL", "APPROVED").contains(to));
        assertThat(row.get("reason_code") != null).isEqualTo(List.of("CHANGES_REQUESTED", "REJECTED").contains(to));
        assertThat(row.get("merchant_id") != null).isEqualTo(to.equals("APPROVED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUBMITTED", "IN_REVIEW", "PENDING_APPROVAL", "CHANGES_REQUESTED", "APPROVED", "REJECTED", "WITHDRAWN"})
    void everyOtherMoveAndEveryStaleVersionIsRefusedAndChangesNothing(String from) {
        Seen application = applicationIn(from);
        List<Object> before = stored(application.id());
        for (String to : STATUSES) {
            if (!ALLOWED.getOrDefault(from, List.of()).contains(to)) {
                assertThat(refusal(moveTo(to, application), 422)).isEqualTo("The application cannot move from " + from + " to " + to);
            }
            for (int wrong : List.of(application.version() - 1, application.version() + 1)) {
                assertThat(refusal(moveTo(to, new Seen(application.id(), wrong)), 409))
                        .contains("It is now " + from + ", version " + application.version());
            }
        }
        assertThat(stored(application.id())).isEqualTo(before);
    }

    @Test
    void whoeverMadeTheCurrentRecommendationCannotApprove() {
        Seen pending = recommended(applicant, MATCHING);
        List<Object> before = stored(pending.id());
        assertThat(refusal(decide("approve", pending, null, firstAdmin), 422)).contains("another administrator must approve");
        assertThat(stored(pending.id())).isEqualTo(before);

        // Going round again does not help: the same administrator is the recommender again.
        Seen returned = seen(decide("request-changes", pending, "BUSINESS_DETAILS_UNCLEAR", firstAdmin));
        Seen second = reviewed(seen(resubmit(returned, MATCHING, applicant)), firstAdmin);
        refusal(decide("approve", second, null, firstAdmin), 422);

        // Only the latest recommendation counts, so an earlier recommender may approve someone else's.
        Seen returnedAgain = seen(decide("request-changes", second, "BUSINESS_DETAILS_UNCLEAR", secondAdmin));
        Seen third = reviewed(seen(resubmit(returnedAgain, MATCHING, applicant)), secondAdmin);
        refusal(decide("approve", third, null, secondAdmin), 422);
        assertThat(data(decide("approve", third, null, firstAdmin)).path("status").asText()).isEqualTo("APPROVED");

        // The database refuses it too.
        assertThatThrownBy(() -> jdbc.update("UPDATE merchant_applications SET approved_by = recommended_by WHERE id = ?", pending.id()))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_merchant_applications_four_eyes");
    }

    @ParameterizedTest
    @CsvSource({NOT_FOUND + ",NOT_FOUND,REGISTRATION_CONFIRMED_MANUALLY", NAME_MISMATCH + ",NAME_MISMATCH,NAME_VARIATION_ACCEPTED"})
    void approvingAgainstTheRegistryCheckNeedsARecordedReason(String number, String check, String override) {
        Seen pending = recommended(applicant, number);
        List<Object> before = stored(pending.id());
        assertThat(refusal(decide("approve", pending, null, secondAdmin), 422)).contains("The registry check is " + check);
        assertThat(refusal(decide("approve", pending, "LEGAL_NAME_UNCLEAR", secondAdmin), 400)).contains("NAME_VARIATION_ACCEPTED");
        assertThat(stored(pending.id())).isEqualTo(before);

        JsonNode approved = data(decide("approve", pending, override, secondAdmin));
        assertThat(approved.path("registryCheck").asText()).isEqualTo(check);
        assertThat(approved.path("reasonCode").asText()).isEqualTo(override);
        assertThat(history(pending.id())).last().asString().contains("PENDING_APPROVAL>APPROVED " + override);

        // The applicant learns neither the result nor that it was overridden.
        for (String path : List.of(OWN, OWN + "/" + pending.id())) {
            assertThat(get(path, applicant).getBody()).contains(pending.id().toString()).doesNotContain("\"" + check + "\"", override, "registryCheck");
        }
    }

    @Test
    void anOverrideIsRefusedWhenTheRegistryCheckMatched() {
        Seen pending = recommended(applicant, MATCHING);
        List<Object> before = stored(pending.id());
        assertThat(refusal(decide("approve", pending, "NAME_VARIATION_ACCEPTED", secondAdmin), 422)).contains("takes no reasonCode");
        assertThat(stored(pending.id())).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"request-changes,REGISTRATION_NUMBER_INCORRECT,REGISTRATION_NOT_VERIFIED", "reject,REGISTRATION_NOT_VERIFIED,REGISTRATION_NUMBER_INCORRECT"})
    void returningOrRejectingNeedsAFittingReasonThatTheApplicantSees(String action, String fitting, String other) {
        Seen inReview = applicationIn("IN_REVIEW");
        List<Object> before = stored(inReview.id());
        for (String reason : new String[]{null, other, "NAME_VARIATION_ACCEPTED", "because", ""}) {
            refusal(decide(action, inReview, reason, firstAdmin), 400);
        }
        assertThat(stored(inReview.id())).isEqualTo(before);

        data(decide(action, inReview, fitting, firstAdmin));
        JsonNode own = data(get(OWN + "/" + inReview.id(), applicant));
        assertThat(own.path("reasonCode").asText()).isEqualTo(fitting);
        assertThat(own.path("history").get(2).path("reasonCode").asText()).isEqualTo(fitting);
    }

    @Test
    void aResubmissionReplacesTheDetailsButNotTheRecordOfTheFailedCheck() {
        Seen inReview = seen(decide("start-review", submit(applicant, NOT_FOUND), null, firstAdmin));
        Seen returned = seen(decide("request-changes", inReview, "REGISTRATION_NUMBER_INCORRECT", firstAdmin));
        var changed = details(MATCHING);
        changed.put("legalName", NAME + " Two");
        changed.put("website", null);
        var body = submission(changed);
        body.put("version", returned.version());

        JsonNode own = data(post(OWN + "/" + returned.id() + "/resubmit", body, applicant));
        assertThat(own.path("status").asText()).isEqualTo("SUBMITTED");
        assertThat(own.path("reasonCode").isNull()).isTrue();
        assertThat(mapper.convertValue(own.path("details"), Map.class)).isEqualTo(changed);

        JsonNode admin = data(get(ADMIN + "/" + returned.id(), secondAdmin));
        assertThat(admin.path("details")).isEqualTo(own.path("details"));
        assertThat(admin.path("registryCheck").asText()).isEqualTo("MATCH");
        assertThat(admin.path("history").get(0).path("registryCheck").asText()).isEqualTo("NOT_FOUND");
        assertThat(admin.path("history").get(1).path("registryCheck").isNull()).isTrue();
        assertThat(admin.path("history").get(3).path("registryCheck").asText()).isEqualTo("MATCH");
    }

    @Test
    void aUserHasOneOpenApplicationAtATimeAndMayApplyAgainAfterwards() {
        Seen first = submit(applicant, MATCHING);
        assertThat(refusal(post(OWN, submission(details(MATCHING)), applicant), 409)).endsWith(first.id().toString());
        assertThat(count("merchant_applications")).isEqualTo(1);
        submit(user("MERCHANT"), MATCHING);

        data(decide("reject", first, "BUSINESS_NOT_SUPPORTED", firstAdmin));
        data(withdraw(submit(applicant, MATCHING), applicant));
        data(decide("approve", recommended(applicant, MATCHING), null, secondAdmin));
        assertThat(memberships(applicant)).hasSize(1);

        // Someone who already has a merchant applies for another business.
        data(decide("approve", recommended(applicant, MATCHING), null, secondAdmin));
        assertThat(memberships(applicant)).hasSize(2);
        // Both customers have the same address. Each merchant comes with its own.
        for (JsonNode merchant : memberships(applicant)) {
            assertThat(pay(applicant, merchant.path("id").asText(), merchant.path("customer").path("id").asText())
                    .getStatusCode().value()).isEqualTo(201);
        }
        assertThat(data(get(OWN, applicant)).path("totalElements").asInt()).isEqualTo(4);
    }

    @Test
    void theReviewerSeesOtherMerchantsWithTheSameName() {
        UUID existing = merchants.create(NAME.toUpperCase(), new Attribution("operator_fixture", "TEST")).merchantId();
        try {
            Seen pending = recommended(applicant, MATCHING);
            assertThat(data(get(ADMIN + "/" + pending.id(), secondAdmin)).path("merchantsWithSameName"))
                    .singleElement().satisfies(id -> assertThat(id.asText()).isEqualTo(existing.toString()));
            // A warning only, since names need not be unique. The new merchant is not reported against itself.
            assertThat(data(decide("approve", pending, null, secondAdmin)).path("merchantsWithSameName")).singleElement()
                    .satisfies(id -> assertThat(id.asText()).isEqualTo(existing.toString()));
        } finally {
            deleteMerchant(existing);
        }
    }

    @Test
    void anApplicationCannotBeApprovedForAnAccountThatCouldNotUseTheMerchant() {
        Seen pending = recommended(applicant, MATCHING);
        List<Object> before = stored(pending.id());
        for (String change : List.of("role = 'ADMIN'", "role = 'MERCHANT', enabled = false")) {
            jdbc.update("UPDATE demo_users SET " + change + " WHERE id = ?", applicant.id());
            assertThat(refusal(decide("approve", pending, null, secondAdmin), 409)).as(change).contains("nobody could use the merchant");
            assertThat(stored(pending.id())).as(change).isEqualTo(before);
        }
        assertThat(data(decide("reject", pending, "BUSINESS_NOT_SUPPORTED", secondAdmin)).path("status").asText()).isEqualTo("REJECTED");
    }

    @Test
    void anApprovalThatFailsAtItsLastStepLeavesNothingBehind() {
        Seen pending = recommended(applicant, MATCHING);
        List<Object> before = stored(pending.id());
        jdbc.execute("ALTER TABLE merchant_application_events ADD CONSTRAINT ck_test_reject CHECK (to_status <> 'APPROVED') NOT VALID");
        try {
            assertThat(refusal(decide("approve", pending, null, secondAdmin), 500)).isEqualTo("An unexpected internal server error occurred");
        } finally {
            jdbc.execute("ALTER TABLE merchant_application_events DROP CONSTRAINT ck_test_reject");
        }
        assertThat(stored(pending.id())).isEqualTo(before);
        assertThat(memberships(applicant)).isEmpty();
        // Nothing is stuck: the same request works once the fault is gone.
        assertThat(data(decide("approve", pending, null, secondAdmin)).path("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void historyCannotBeEditedAndItsPeopleCannotBeDeleted() {
        Seen application = submit(applicant, MATCHING);
        assertThatThrownBy(() -> jdbc.update("UPDATE merchant_application_events SET actor_user_id = ? WHERE application_id = ?",
                firstAdmin.id(), application.id())).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM demo_users WHERE id = ?", applicant.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
