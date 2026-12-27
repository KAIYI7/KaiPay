package com.lky.kaipay.common.api;

import com.lky.kaipay.common.exception.ErrorCode;
import jakarta.validation.Constraint;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Callers and translations rely on the codes: each is documented, in use, and has the status it always had. */
class ErrorCodeContractUnitTest {
    private static final Path MAIN = Path.of("src/main/java");
    /** Written down here on purpose: a code with another status would change the answer of the endpoint that uses it. */
    private static final Map<String, Integer> STATUS_BY_EXCEPTION = Map.of(
            "EntityNotFoundException", 404, "ConflictException", 409, "IdempotencyConflictException", 409,
            "InvalidRequestException", 400, "InvalidRefundException", 400, "InvalidStateTransitionException", 422);
    /** The same for the codes that are written without one of those exceptions. */
    private static final Map<ErrorCode, Integer> STATUS_BY_CODE = Map.ofEntries(
            Map.entry(ErrorCode.VALIDATION_FAILED, 400), Map.entry(ErrorCode.MALFORMED_REQUEST_BODY, 400),
            Map.entry(ErrorCode.UNSUPPORTED_BODY_TYPE, 415),
            Map.entry(ErrorCode.INVALID_PARAMETER, 400), Map.entry(ErrorCode.MISSING_HEADER, 400),
            Map.entry(ErrorCode.UNAUTHORIZED, 401), Map.entry(ErrorCode.FORBIDDEN, 403), Map.entry(ErrorCode.RATE_LIMITED, 429),
            Map.entry(ErrorCode.INTERNAL_ERROR, 500), Map.entry(ErrorCode.TEMPORARILY_UNAVAILABLE, 503),
            Map.entry(ErrorCode.INVALID_FORM, 400), Map.entry(ErrorCode.ROUTE_NOT_FOUND, 404),
            Map.entry(ErrorCode.UNSUPPORTED_FORM_TYPE, 415), Map.entry(ErrorCode.CONCURRENT_REQUEST, 409),
            Map.entry(ErrorCode.DEMO_FULL, 429), Map.entry(ErrorCode.DEMO_VISITOR_LIMIT, 429), Map.entry(ErrorCode.DEMO_ACTIONS_USED_UP, 422),
            Map.entry(ErrorCode.INVALID_JOURNAL, 400), Map.entry(ErrorCode.UNBALANCED_JOURNAL, 422));

    @Test
    void theDocumentListsExactlyTheCodesWithTheirStatus() throws IOException {
        Map<String, Integer> documented = new HashMap<>();
        var rows = Pattern.compile("(?m)^\\| `([A-Z_]+)` \\| (\\d{3}) \\| \\S").matcher(document());
        while (rows.find()) {
            assertThat(documented.put(rows.group(1), Integer.valueOf(rows.group(2)))).as(rows.group(1) + " documented twice").isNull();
        }
        assertThat(documented).isEqualTo(Arrays.stream(ErrorCode.values())
                .collect(Collectors.toMap(Enum::name, code -> code.status().value())));
    }

    @Test
    void theDocumentListsExactlyTheFieldCodes() throws IOException {
        List<String> documented = new ArrayList<>();
        var rows = Pattern.compile("(?m)^\\| `([A-Z_]+)` \\| \\D").matcher(document());
        while (rows.find()) documented.add(rows.group(1));
        assertThat(documented).containsExactlyInAnyOrder(
                Arrays.stream(FieldErrorCode.values()).map(Enum::name).toArray(String[]::new));
    }

    @Test
    void everyRefusalKeepsTheStatusOfItsException() {
        String source = sources();
        var sites = Pattern.compile("new (?:[\\w.]+\\.)?(\\w+Exception)\\(\\s*ErrorCode\\.(\\w+)").matcher(source);
        int found = 0;
        Set<ErrorCode> pinned = new HashSet<>(STATUS_BY_CODE.keySet());
        while (sites.find()) {
            found++;
            ErrorCode code = ErrorCode.valueOf(sites.group(2));
            pinned.add(code);
            assertThat(code.status().value()).as(sites.group()).isEqualTo(STATUS_BY_EXCEPTION.get(sites.group(1)));
        }
        STATUS_BY_CODE.forEach((code, status) -> assertThat(code.status().value()).as(code.name()).isEqualTo(status));
        assertThat(pinned).containsExactlyInAnyOrder(ErrorCode.values());
        // A site that passes its code in another way would escape the check above.
        long all = Pattern.compile("new (?:[\\w.]+\\.)?(" + String.join("|", STATUS_BY_EXCEPTION.keySet()) + ")\\(").matcher(source).results().count();
        assertThat(found).isEqualTo((int) all).isGreaterThan(80);
    }

    @Test
    void everyCodeIsInUse() {
        String source = sources();
        assertThat(ErrorCode.values()).allSatisfy(code ->
                assertThat(Pattern.compile("\\bErrorCode\\." + code + "\\b").matcher(source).find()).as(code.name()).isTrue());
    }

    @Test
    void eachValidationRuleKeepsItsFieldCode() {
        assertThat(Stream.of("NotNull", "NotBlank", "Size", "Pattern", "Positive", "AssertTrue", "Email", null).map(FieldErrorCode::of))
                .containsExactly(FieldErrorCode.REQUIRED, FieldErrorCode.REQUIRED, FieldErrorCode.TOO_LONG, FieldErrorCode.INVALID_FORMAT,
                        FieldErrorCode.NOT_POSITIVE, FieldErrorCode.NOT_CONFIRMED, FieldErrorCode.INVALID, FieldErrorCode.INVALID);
    }

    @Test
    void everyValidationRuleInUseHasAFieldCode() throws Exception {
        List<Annotation> rules = new ArrayList<>();
        Path classes = Path.of("target/classes");
        for (Path file : files(classes, ".class")) {
            String name = classes.relativize(file).toString().replaceAll("[/\\\\]", ".").replaceAll("\\.class$", "");
            for (var field : Class.forName(name, false, getClass().getClassLoader()).getDeclaredFields()) {
                for (Annotation rule : field.getAnnotations()) {
                    if (rule.annotationType().isAnnotationPresent(Constraint.class)) rules.add(rule);
                }
            }
        }
        assertThat(rules).hasSizeGreaterThan(20).allSatisfy(rule -> {
            assertThat(FieldErrorCode.of(rule.annotationType().getSimpleName())).as(rule.toString()).isNotEqualTo(FieldErrorCode.INVALID);
            // Size means TOO_LONG, so a minimum needs a code of its own.
            if (rule instanceof Size size) assertThat(size.min()).as(rule.toString()).isZero();
        });
    }

    private static String document() throws IOException {
        return Files.readString(Path.of("../docs/error-codes.md"));
    }

    private static String sources() {
        return files(MAIN, ".java").stream().map(file -> {
            try { return Files.readString(file); } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }).collect(Collectors.joining("\n"));
    }

    private static List<Path> files(Path root, String suffix) {
        try (var paths = Files.walk(root)) {
            return paths.filter(path -> path.toString().endsWith(suffix)).toList();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
