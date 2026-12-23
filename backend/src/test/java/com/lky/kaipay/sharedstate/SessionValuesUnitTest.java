package com.lky.kaipay.sharedstate;

import com.lky.kaipay.security.DemoPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.DefaultCsrfToken;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionValuesUnitTest {
    private final SessionValues values = new SessionValues();
    private final DemoPrincipal user = new DemoPrincipal(UUID.randomUUID(), "wei-李", null, "OPERATOR", true, Long.MAX_VALUE);

    private static SecurityContext signedIn(DemoPrincipal user, Object credentials) {
        return new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, credentials, user.getAuthorities()));
    }
    private Object roundTrip(Object value) { return values.deserialize(values.serialize(value)); }

    @Test void everyKindOfSessionValueSurvives() {
        assertThat(roundTrip(1200)).isEqualTo(1200);
        assertThat(roundTrip(Long.MIN_VALUE)).isEqualTo(Long.MIN_VALUE);
        assertThat(roundTrip(new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "token"))).isInstanceOfSatisfying(CsrfToken.class, token ->
                assertThat(List.of(token.getHeaderName(), token.getParameterName(), token.getToken())).containsExactly("X-CSRF-TOKEN", "_csrf", "token"));
        Authentication read = ((SecurityContext) roundTrip(signedIn(user, null))).getAuthentication();
        assertThat(read).isInstanceOf(UsernamePasswordAuthenticationToken.class);
        assertThat(read.isAuthenticated()).isTrue();
        assertThat(read.getPrincipal()).isEqualTo(user);
        assertThat(read.getCredentials()).isNull();
        assertThat(read.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_OPERATOR");
    }
    @Test void noValueIsStoredAsNothingAndReadAsAbsent() {
        assertThat(values.serialize(null)).isEmpty();
        assertThat(values.deserialize(new byte[0])).isNull();
        assertThat(values.deserialize(null)).isNull();
    }
    @Test void onlyASignedInUserWithoutAnyPasswordCanBeStored() {
        var withHash = new DemoPrincipal(user.id(), "a", "{bcrypt}hash", "ADMIN", true, 1);
        for (Object refused : List.of(signedIn(withHash, null), signedIn(user, "password"), new SecurityContextImpl(),
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.unauthenticated(user, null)),
                new SecurityContextImpl(new TestingAuthenticationToken(user, null, "ROLE_ADMIN")),
                "text", 1.5, List.of(1), user)) {
            assertThatThrownBy(() -> values.serialize(refused)).as(refused.getClass().getSimpleName()).isInstanceOf(SerializationException.class);
        }
    }
    @Test void theStoredBytesNameNoClass() {
        for (Object value : List.of(1, 1L, new DefaultCsrfToken("h", "p", "t"), signedIn(user, null))) {
            assertThat(new String(values.serialize(value), StandardCharsets.ISO_8859_1)).doesNotContain("java", "org.", "com.", "kaipay");
        }
    }
    @Test void anotherVersionADamagedValueAndRandomBytesReadAsAbsent() {
        for (Object value : List.of(1, 1L, new DefaultCsrfToken("h", "p", "t"), signedIn(user, null))) {
            byte[] stored = values.serialize(value);
            for (int length = 0; length < stored.length; length++) assertThat(values.deserialize(Arrays.copyOf(stored, length))).isNull();
            assertThat(values.deserialize(Arrays.copyOf(stored, stored.length + 1))).as("something follows").isNull();
            for (int position : new int[]{0, 1}) {
                byte[] other = stored.clone();
                other[position] = 9;
                assertThat(values.deserialize(other)).isNull();
            }
        }
        var random = new Random(1);
        for (int i = 0; i < 100_000; i++) {
            byte[] bytes = new byte[random.nextInt(64)];
            random.nextBytes(bytes);
            if (bytes.length > 1) { bytes[0] = 1; bytes[1] = (byte) "ILCU".charAt(i % 4); }
            assertThatCode(() -> values.deserialize(bytes)).doesNotThrowAnyException();
        }
    }
}
