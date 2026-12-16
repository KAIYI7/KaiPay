package com.lky.kaipay.onboarding.domain;

import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ApplicationDetailsUnitTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private static ApplicationDetails details(String name, String number, String email, String website, String description) {
        return new ApplicationDetails(name, BusinessType.RETAIL, number, email, website, description);
    }

    private static List<String> invalidFields(ApplicationDetails details) {
        return VALIDATOR.validate(details).stream().map(violation -> violation.getPropertyPath().toString()).distinct().toList();
    }

    private static List<String> withName(String name) {
        return invalidFields(details(name, "SIM-12345678", "owner@example.com", null, "Coffee"));
    }

    private static List<String> withNumber(String number) {
        return invalidFields(details("Kedai Kopi", number, "owner@example.com", null, "Coffee"));
    }

    private static List<String> withEmail(String email) {
        return invalidFields(details("Kedai Kopi", "SIM-12345678", email, null, "Coffee"));
    }

    private static List<String> withWebsite(String website) {
        return invalidFields(details("Kedai Kopi", "SIM-12345678", "owner@example.com", website, "Coffee"));
    }

    private static List<String> withDescription(String description) {
        return invalidFields(details("Kedai Kopi", "SIM-12345678", "owner@example.com", null, description));
    }

    @Test
    void textIsTrimmedAndItsLongestFormFits() {
        ApplicationDetails details = details("  Kedai Kopi ", "SIM-12345678", "owner@example.com", null, " Coffee ");
        assertThat(details.legalName()).isEqualTo("Kedai Kopi");
        assertThat(details.description()).isEqualTo("Coffee");
        assertThat(invalidFields(details)).isEmpty();
        assertThat(withName("n".repeat(100))).isEmpty();
        assertThat(withName("n".repeat(101))).containsExactly("legalName");
        assertThat(withDescription("d".repeat(200))).isEmpty();
        assertThat(withDescription("d".repeat(201))).containsExactly("description");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", " ", "Tab\tinside", "Null\0inside", "C1\u0085inside"})
    void unusableTextIsRejected(String text) {
        assertThat(withName(text)).containsExactly("legalName");
        assertThat(withDescription(text)).containsExactly("description");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Kedai Kopi", "咖啡店", "Café \"Öl\" & Söhne", "ń", "<script>"})
    void anAcceptedNameCanAlwaysBecomeAMerchant(String name) {
        assertThat(withName(name)).isEmpty();
        assertThat(MerchantLifecycleService.normalizeName(name)).isEqualTo(name);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "12345678", "SIM-1234567", "SIM-123456789", "sim-12345678", "SIM-1234567a", "SIM-12345678\n", "202301012345"})
    void onlyASimulatedRegistrationNumberIsAccepted(String number) {
        assertThat(withNumber(number)).containsExactly("registrationNumber");
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner@example.com", "a.b+c_d-1@mail.example.org", "owner@kedai-kopi.example", "owner@shop.kedai.test", "x@y.invalid"})
    void anExampleDomainEmailIsAccepted(String email) {
        assertThat(withEmail(email)).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "owner", "@example.com", "owner@gmail.com", "owner@example.com.my", "owner@notexample.com",
            "owner@example.com@evil.com", "owner@example", "owner@test", "owner@example.com\n", "Owner <owner@example.com>"})
    void aRealOrMalformedEmailIsRejected(String email) {
        assertThat(withEmail(email)).containsExactly("contactEmail");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"https://example.com", "https://example.com/", "https://www.example.net/shop/kopi-1", "https://kedai.test/~a_b.html"})
    void anExampleDomainWebsiteIsAcceptedAndOptional(String website) {
        assertThat(withWebsite(website)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "example.com", "http://example.com", "https://google.com", "https://example.com.evil.com", "javascript:alert(1)",
            "https://user:pass@example.com", "https://example.com:8443/", "https://example.com/?next=x", "https://example.com/#x",
            "https://127.0.0.1", "https://evil.com/example.com", "https://example.com/\n"})
    void anyOtherWebsiteIsRejected(String website) {
        assertThat(withWebsite(website)).containsExactly("website");
    }

    @Test
    void longAddressesAreRejectedWithoutDelay() {
        String labels = ("a".repeat(63) + ".").repeat(50_000);
        assertThat(withEmail("owner@" + labels)).containsExactly("contactEmail");
        assertThat(withWebsite("https://" + labels)).containsExactly("website");
        assertThat(withEmail("o".repeat(64) + "@" + ("a".repeat(30) + ".").repeat(2) + "example.com")).isEmpty();
        assertThat(withEmail("o".repeat(64) + "@" + ("a".repeat(60) + ".").repeat(2) + "example.com")).containsExactly("contactEmail");
    }

    @ParameterizedTest
    @CsvSource({"SIM-40400000,NOT_FOUND", "SIM-40900000,NAME_MISMATCH", "SIM-00000000,MATCH", "SIM-12345678,MATCH", "SIM-40400001,MATCH"})
    void onlyTheReservedNumbersFailTheRegistryCheck(String number, RegistryCheck expected) {
        assertThat(withNumber(number)).isEmpty();
        assertThat(RegistryCheck.of(number)).isEqualTo(expected);
    }
}
