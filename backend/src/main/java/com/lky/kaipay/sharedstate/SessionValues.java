package com.lky.kaipay.sharedstate;

import com.lky.kaipay.security.DemoPrincipal;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.csrf.DefaultCsrfToken;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;

/**
 * The four kinds of value in a session, as a version, a letter and plain fields. No class name is ever stored or read, so
 * whoever can write to Redis cannot make KaiPay load a class. A value of another version or a damaged one reads as absent:
 * the user signs in again. Storing anything else fails loudly, so a new session attribute needs a decision here.
 */
final class SessionValues implements RedisSerializer<Object> {
    private static final byte VERSION = 1;

    @Override public byte[] serialize(Object value) {
        // Spring Session stores "no value" when an attribute is removed.
        if (value == null) return new byte[0];
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            switch (value) {
                case Integer number -> { out.writeByte('I'); out.writeInt(number); }
                case Long number -> { out.writeByte('L'); out.writeLong(number); }
                case DefaultCsrfToken token -> {
                    out.writeByte('C');
                    out.writeUTF(token.getHeaderName());
                    out.writeUTF(token.getParameterName());
                    out.writeUTF(token.getToken());
                }
                case SecurityContext context -> { out.writeByte('U'); writeUser(out, context.getAuthentication()); }
                default -> throw new SerializationException("A session cannot store a " + value.getClass().getName());
            }
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return bytes.toByteArray();
    }

    @Override public Object deserialize(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readByte() != VERSION) return null;
            Object value = switch (in.readByte()) {
                case 'I' -> in.readInt();
                case 'L' -> in.readLong();
                case 'C' -> new DefaultCsrfToken(in.readUTF(), in.readUTF(), in.readUTF());
                case 'U' -> readUser(in);
                default -> null;
            };
            return in.read() == -1 ? value : null;
        } catch (IOException | IllegalArgumentException damaged) {
            return null;
        }
    }

    private static void writeUser(DataOutputStream out, Authentication authentication) throws IOException {
        if (!(authentication instanceof UsernamePasswordAuthenticationToken) || !authentication.isAuthenticated()
                || authentication.getCredentials() != null
                || !(authentication.getPrincipal() instanceof DemoPrincipal user) || user.password() != null) {
            throw new SerializationException("A session stores only a signed-in user, without any password");
        }
        out.writeLong(user.id().getMostSignificantBits());
        out.writeLong(user.id().getLeastSignificantBits());
        out.writeUTF(user.username());
        out.writeUTF(user.role());
        out.writeLong(user.credentialVersion());
    }

    /** SessionIdentityFilter compares the user with the database on every request, so a role in Redis grants nothing. */
    private static SecurityContext readUser(DataInputStream in) throws IOException {
        var user = new DemoPrincipal(new UUID(in.readLong(), in.readLong()), in.readUTF(), null, in.readUTF(), true, in.readLong());
        return new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities()));
    }
}
