package com.lky.kaipay.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.lky.kaipay.onboarding.domain.ReviewReason;
import com.lky.kaipay.onboarding.service.OnboardingApplicantService;
import com.lky.kaipay.onboarding.service.OnboardingReviewService;
import com.lky.kaipay.security.DemoIdentityStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Who can reach the application routes, what each side sees, and which input is accepted. */
class OnboardingAccessIntegrationTest extends AbstractOnboardingIntegrationTest {

    @Autowired private OnboardingApplicantService applications;
    @Autowired private OnboardingReviewService reviews;
    @Autowired private DemoIdentityStore identities;

    private record Route(HttpMethod method, String path) {
    }

    private static List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private int code(Route route, Object body, User user) {
        return call(route.method(), route.path(), route.method() == HttpMethod.GET ? null : body, user).getStatusCode().value();
    }

    @Test
    void rolesSessionsAndCsrfAreRequiredAndNoOtherRouteIsOpen() {
        Seen mine = submit(applicant, MATCHING);
        List<Object> before = stored(mine.id());
        String own = OWN + "/" + mine.id();
        String admin = ADMIN + "/" + mine.id();
        // Valid for every action, so that only the access rules can refuse it.
        var body = submission(details(MATCHING));
        body.put("version", mine.version());
        body.put("reasonCode", "BUSINESS_NOT_SUPPORTED");

        List<Route> applicantRoutes = List.of(new Route(HttpMethod.GET, OWN), new Route(HttpMethod.GET, own), new Route(HttpMethod.POST, OWN),
                new Route(HttpMethod.POST, own + "/resubmit"), new Route(HttpMethod.POST, own + "/withdraw"));
        List<Route> adminRoutes = new ArrayList<>(List.of(new Route(HttpMethod.GET, ADMIN), new Route(HttpMethod.GET, admin)));
        for (String action : List.of("start-review", "request-changes", "recommend", "approve", "reject")) {
            adminRoutes.add(new Route(HttpMethod.POST, admin + "/" + action));
        }
        // An unknown session. Without any Cookie header the test client would add cookies it remembers from other requests.
        HttpHeaders noSession = new HttpHeaders();
        noSession.set(HttpHeaders.COOKIE, "JSESSIONID=unknown");
        User anonymous = new User(applicant.account(), noSession);
        for (var routes : List.of(applicantRoutes, adminRoutes)) {
            User wrongRole = routes == applicantRoutes ? firstAdmin : applicant;
            User rightRole = routes == applicantRoutes ? applicant : firstAdmin;
            HttpHeaders noToken = new HttpHeaders();
            noToken.putAll(rightRole.headers());
            noToken.remove("X-CSRF-TOKEN");
            for (Route route : routes) {
                assertThat(code(route, body, anonymous)).as("anonymous " + route).isEqualTo(401);
                assertThat(code(route, body, wrongRole)).as("wrong role " + route).isEqualTo(403);
                if (route.method() == HttpMethod.POST) {
                    assertThat(code(route, body, new User(rightRole.account(), noToken))).as("no CSRF token " + route).isEqualTo(403);
                }
            }
        }
        for (HttpMethod method : List.of(HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
            for (String path : List.of(OWN, own, own + "/withdraw")) {
                assertThat(code(new Route(method, path), body, applicant)).as(method + " " + path).isEqualTo(403);
            }
            for (String path : List.of(ADMIN, admin, admin + "/approve")) {
                assertThat(code(new Route(method, path), body, firstAdmin)).as(method + " " + path).isEqualTo(403);
            }
        }
        for (String path : List.of(ADMIN, admin, admin + "/activate", admin + "/withdraw")) {
            assertThat(code(new Route(HttpMethod.POST, path), body, firstAdmin)).as("POST " + path).isEqualTo(403);
        }
        assertThat(stored(mine.id())).isEqualTo(before);
        assertThat(count("merchant_applications")).isEqualTo(1);
    }

    @Test
    void anotherUsersApplicationLooksMissing() {
        Seen mine = submit(applicant, MATCHING);
        List<Object> before = stored(mine.id());
        User stranger = user("MERCHANT");
        String missing = refusal(get(OWN + "/" + UUID.randomUUID(), stranger), 404);
        assertThat(refusal(get(OWN + "/" + mine.id(), stranger), 404)).isEqualTo(missing);
        assertThat(refusal(withdraw(mine, stranger), 404)).isEqualTo(missing);
        assertThat(refusal(withdraw(new Seen(mine.id(), 99), stranger), 404)).as("not even that the version differs").isEqualTo(missing);
        assertThat(refusal(resubmit(mine, MATCHING, stranger), 404)).isEqualTo(missing);
        assertThat(data(get(OWN, stranger)).path("totalElements").asInt()).isZero();
        assertThat(stored(mine.id())).isEqualTo(before);
        assertThat(refusal(decide("start-review", new Seen(UUID.randomUUID(), 1), null, firstAdmin), 404)).isEqualTo(missing);
        assertThat(refusal(get(ADMIN + "/" + UUID.randomUUID(), firstAdmin), 404)).isEqualTo(missing);
    }

    @Test
    void eachSideSeesExactlyItsDocumentedFields() {
        Seen pending = recommended(applicant, MATCHING);
        JsonNode own = data(get(OWN + "/" + pending.id(), applicant));
        assertThat(fields(own)).containsExactly("applicationId", "status", "version", "details", "reasonCode", "merchantId",
                "customerId", "createdAt", "updatedAt", "history");
        assertThat(own.path("history")).hasSize(3).allSatisfy(event ->
                assertThat(fields(event)).containsExactly("status", "reasonCode", "createdAt"));
        assertThat(own.path("merchantId").isNull() && own.path("customerId").isNull()).isTrue();
        assertThat(data(get(OWN, applicant)).path("content")).singleElement().satisfies(summary ->
                assertThat(fields(summary)).containsExactly("applicationId", "status", "version", "legalName", "createdAt", "updatedAt"));

        JsonNode admin = data(get(ADMIN + "/" + pending.id(), secondAdmin));
        assertThat(fields(admin)).containsExactly("applicationId", "status", "version", "applicant", "applicantInvitedBy", "details", "registryCheck",
                "merchantsWithSameName", "reasonCode", "recommendedBy", "merchantId", "createdAt", "updatedAt", "history");
        assertThat(admin.path("history")).allSatisfy(event ->
                assertThat(fields(event)).containsExactly("status", "reasonCode", "registryCheck", "actor", "createdAt"));
        assertThat(data(get(ADMIN, secondAdmin)).path("content")).singleElement().satisfies(summary ->
                assertThat(fields(summary)).containsExactly("applicationId", "status", "version", "legalName", "applicant",
                        "registryCheck", "createdAt", "updatedAt"));
        assertThat(admin.path("applicant").path("username").asText()).isEqualTo(applicant.account().username());
        assertThat(admin.path("recommendedBy").path("userId").asText()).isEqualTo(firstAdmin.id().toString());
        assertThat(admin.path("applicantInvitedBy").isNull()).as("made by the operator, not invited").isTrue();
        assertThat(admin.path("history")).hasSize(3);
        assertThat(admin.path("history").get(2).path("actor").path("username").asText()).isEqualTo(firstAdmin.account().username());
        assertThat(fields(admin.path("applicant"))).as("no hash or credential version").containsExactly("userId", "username");
    }

    @Test
    void theAdministratorListFiltersByStatusNewestFirstInBoundedPages() {
        Seen older = submit(applicant, NOT_FOUND);
        Seen newer = submit(user("MERCHANT"), MATCHING);
        data(decide("start-review", newer, null, firstAdmin));

        JsonNode all = data(get(ADMIN, firstAdmin)).path("content");
        assertThat(all.findValuesAsText("applicationId")).containsExactly(newer.id().toString(), older.id().toString());
        assertThat(all.get(1).path("registryCheck").asText()).isEqualTo("NOT_FOUND");
        JsonNode submitted = data(get(ADMIN + "?status=SUBMITTED", firstAdmin));
        assertThat(submitted.path("totalElements").asInt()).isEqualTo(1);
        assertThat(submitted.path("content").findValuesAsText("applicationId")).containsExactly(older.id().toString());
        assertThat(data(get(ADMIN + "?page=1&size=1", firstAdmin)).path("content").findValuesAsText("applicationId"))
                .containsExactly(older.id().toString());
        for (String query : List.of("?status=OPEN", "?status=", "?status=0", "?stauts=SUBMITTED", "?page=-1", "?page=101", "?size=0", "?size=101")) {
            refusal(get(ADMIN + query, firstAdmin), 400);
        }
        for (String query : List.of("?status=SUBMITTED", "?applicant=" + applicant.id(), "?size=101")) {
            refusal(get(OWN + query, applicant), 400);
        }
    }

    @Test
    void invalidSubmissionsAreRefusedByFieldAndStoreNothing() {
        var invalid = new LinkedHashMap<String, Map<String, Object>>();
        var unticked = submission(details(MATCHING));
        unticked.remove("detailsSynthetic");
        invalid.put("detailsSynthetic", unticked);
        var incomplete = submission(details(MATCHING));
        incomplete.put("detailsComplete", false);
        invalid.put("detailsComplete", incomplete);
        var realEmail = details(MATCHING);
        realEmail.put("contactEmail", "owner@gmail.com");
        invalid.put("details.contactEmail", submission(realEmail));
        var controlCharacter = details(MATCHING);
        controlCharacter.put("legalName", "Kedai\u0000Kopi");
        invalid.put("details.legalName", submission(controlCharacter));
        var noDetails = submission(details(MATCHING));
        noDetails.put("details", null);
        invalid.put("details", noDetails);
        invalid.forEach((field, body) -> {
            var response = post(OWN, body, applicant);
            assertThat(response.getStatusCode().value()).as(field).isEqualTo(400);
            assertThat(json(response).path("code").asText()).as(field).isEqualTo("VALIDATION_FAILED");
            assertThat(json(response).path("validationErrors")).as(field).singleElement().satisfies(error -> {
                assertThat(error.path("field").asText()).isEqualTo(field);
                assertThat(error.path("code").asText()).isEqualTo(switch (field) {
                    case "details" -> "REQUIRED";
                    case "detailsSynthetic", "detailsComplete" -> "NOT_CONFIRMED";
                    default -> "INVALID_FORMAT";
                });
            });
        });
        for (Object type : List.of("SOMETHING_ELSE", 0, "0")) {
            var unknownType = details(MATCHING);
            unknownType.put("businessType", type);
            refusal(post(OWN, submission(unknownType), applicant), 400);
        }
        assertThat(count("merchant_applications")).isZero();
    }

    @Test
    void theClientCannotChooseItsStatusCheckOrOwner() {
        var forged = submission(details(NOT_FOUND));
        forged.putAll(Map.of("status", "APPROVED", "registryCheck", "MATCH", "applicantUserId", firstAdmin.id(), "version", 7));
        Seen created = seen(post(OWN, forged, applicant));
        assertThat(created.version()).isEqualTo(1);
        assertThat(history(created.id())).containsExactly("1 null>SUBMITTED null NOT_FOUND " + applicant.id());

        // An action without a version cannot overwrite anything.
        String action = ADMIN + "/" + created.id() + "/reject";
        assertThat(json(post(action, Map.of("reasonCode", "BUSINESS_NOT_SUPPORTED"), firstAdmin)).path("validationErrors"))
                .singleElement().satisfies(error -> assertThat(error.path("field").asText()).isEqualTo("version"));
        // Nor can a position in the list of codes stand for a code.
        for (Object position : List.of(3, "3")) {
            refusal(post(action, Map.of("version", created.version(), "reasonCode", position), firstAdmin), 400);
        }
        assertThat(status(created.id())).isEqualTo("SUBMITTED");
    }

    /** The routes already check the role. The services must not depend on that. */
    @Test
    void theServicesCheckTheRoleThemselves() {
        Seen mine = submit(applicant, MATCHING);
        List<Object> before = stored(mine.id());
        UUID id = mine.id();
        Map<String, Runnable> forAdministrators = Map.of(
                "list", () -> reviews.applications(null, 0, 20),
                "read", () -> reviews.application(id),
                "start-review", () -> reviews.startReview(id, 1),
                "recommend", () -> reviews.recommend(id, 1),
                "request-changes", () -> reviews.requestChanges(id, 1, ReviewReason.LEGAL_NAME_UNCLEAR),
                "reject", () -> reviews.reject(id, 1, ReviewReason.BUSINESS_NOT_SUPPORTED),
                "approve", () -> reviews.approve(id, 1, null));
        Map<String, Runnable> forApplicants = Map.of(
                "list", () -> applications.applications(0, 20),
                "read", () -> applications.application(id),
                "submit", () -> applications.submit(null),
                "resubmit", () -> applications.resubmit(id, 1, null),
                "withdraw", () -> applications.withdraw(id, 1));
        try {
            for (User signedIn : new User[]{applicant, null}) {
                signInDirectly(signedIn);
                forAdministrators.forEach((name, call) -> assertThatThrownBy(call::run).as(name).isInstanceOf(AccessDeniedException.class));
            }
            for (User signedIn : new User[]{firstAdmin, null}) {
                signInDirectly(signedIn);
                forApplicants.forEach((name, call) -> assertThatThrownBy(call::run).as(name).isInstanceOf(AccessDeniedException.class));
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(stored(id)).isEqualTo(before);
    }

    private void signInDirectly(User user) {
        SecurityContextHolder.clearContext();
        if (user != null) {
            var principal = identities.findById(user.id()).orElseThrow();
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities()));
        }
    }
}
