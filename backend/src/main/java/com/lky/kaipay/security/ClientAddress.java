package com.lky.kaipay.security;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.util.Collections;

/**
 * The address that the sign-in, API and payer limits count. Behind the one trusted proxy it is the address that this proxy
 * saw, from a header that the proxy always replaces. The header means nothing from any other sender, and nothing else in
 * KaiPay reads it.
 */
public final class ClientAddress {
    static final String HEADER = "X-KaiPay-Client-Address";
    private final InetAddress trustedProxy;

    /** @param trustedProxy one exact IP address, or blank if clients connect directly */
    public ClientAddress(String trustedProxy) {
        this.trustedProxy = trustedProxy.isBlank() ? null : InetAddress.ofLiteral(trustedProxy);
    }

    /** Null if the trusted proxy did not name exactly one address. The limits refuse that: they never count the proxy. */
    public String of(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        if (trustedProxy == null || !trustedProxy.equals(parse(peer))) return peer;
        var values = Collections.list(request.getHeaders(HEADER));
        InetAddress client = values.size() == 1 ? parse(values.getFirst()) : null;
        return client == null ? null : client.getHostAddress();
    }

    /** Never looks a name up. */
    private static InetAddress parse(String address) {
        try {
            return InetAddress.ofLiteral(address);
        } catch (IllegalArgumentException notAnAddress) {
            return null;
        }
    }
}
