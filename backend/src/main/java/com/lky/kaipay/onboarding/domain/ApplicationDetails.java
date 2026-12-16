package com.lky.kaipay.onboarding.domain;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * What the applicant enters. The formats accept synthetic values only: a SIM- number, and addresses on domains that
 * are reserved for examples, so a real business or person cannot be entered by accident. The website is never fetched.
 */
public record ApplicationDetails(
        @NotBlank(message = "legalName is required")
        @Size(max = 100, message = "legalName must be at most 100 characters")
        @Pattern(regexp = NO_CONTROL_CHARACTERS, message = "legalName must not contain control characters")
        String legalName,

        @NotNull(message = "businessType is required")
        BusinessType businessType,

        @NotNull(message = "registrationNumber is required")
        @Pattern(regexp = "SIM-[0-9]{8}", message = "registrationNumber must be a simulated number: SIM- and 8 digits")
        String registrationNumber,

        @NotNull(message = "contactEmail is required")
        @Size(max = 150, message = "contactEmail must be at most 150 characters")
        @Pattern(regexp = "[A-Za-z0-9._+-]{1,64}@" + EXAMPLE_HOST,
                message = "contactEmail must be on an example domain, such as owner@example.com")
        String contactEmail,

        @Size(max = 200, message = "website must be at most 200 characters")
        @Pattern(regexp = "https://" + EXAMPLE_HOST + "(?:/[A-Za-z0-9._~/-]*)?",
                message = "website must be an https address on an example domain, such as https://example.com/shop")
        String website,

        @NotBlank(message = "description is required")
        @Size(max = 200, message = "description must be at most 200 characters")
        @Pattern(regexp = NO_CONTROL_CHARACTERS, message = "description must not contain control characters")
        String description
) {
    /** Same rule as MerchantLifecycleService.normalizeName, so an accepted name can always become a merchant. */
    private static final String NO_CONTROL_CHARACTERS = "\\P{Cc}*";
    /** RFC 2606: example.com, .net and .org, and everything under .example, .invalid and .test. */
    private static final String EXAMPLE_HOST =
            "(?:[A-Za-z0-9-]{1,63}\\.){0,3}(?:example\\.(?:com|net|org)|[A-Za-z0-9-]{1,63}\\.(?:example|invalid|test))";

    public ApplicationDetails {
        legalName = legalName == null ? null : legalName.strip();
        description = description == null ? null : description.strip();
    }
}
