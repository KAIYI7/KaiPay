package com.lky.kaipay.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientAddressUnitTest {
    private static String address(String proxy, String peer, String... header) {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr(peer);
        for (String value : header) request.addHeader(ClientAddress.HEADER, value);
        // Headers that KaiPay never trusts, from anyone.
        request.addHeader("X-Forwarded-For", "192.0.2.99");
        request.addHeader("Forwarded", "for=192.0.2.99");
        return new ClientAddress(proxy).of(request);
    }

    @Test void withoutATrustedProxyTheHeaderMeansNothing() {
        assertThat(address("", "127.0.0.1", "192.0.2.1")).isEqualTo("127.0.0.1");
    }
    @Test void anyOtherSenderCannotChooseItsAddress() {
        assertThat(address("127.0.0.1", "192.0.2.7", "192.0.2.1")).isEqualTo("192.0.2.7");
        assertThat(address("127.0.0.1", "127.0.0.2", "192.0.2.1")).isEqualTo("127.0.0.2");
    }
    @Test void theTrustedProxyNamesTheClient() {
        assertThat(address("127.0.0.1", "127.0.0.1", "192.0.2.1")).isEqualTo("192.0.2.1");
        // One client must not get a second budget by another spelling of its address.
        assertThat(address("127.0.0.1", "127.0.0.1", "2001:DB8::1")).isEqualTo(address("127.0.0.1", "127.0.0.1", "2001:db8:0:0:0:0:0:1"));
        assertThat(address("::1", "0:0:0:0:0:0:0:1", "192.0.2.1")).isEqualTo("192.0.2.1");
    }
    @Test void oneIpv6NetworkIsOneVisitor() {
        assertThat(ClientAddress.visitor("2001:db8:1:2::1")).isEqualTo(ClientAddress.visitor("2001:db8:1:2:ffff:ffff:ffff:ffff"))
                .isNotEqualTo(ClientAddress.visitor("2001:db8:1:3::1"));
        assertThat(ClientAddress.visitor("192.0.2.1")).isEqualTo("192.0.2.1").isNotEqualTo(ClientAddress.visitor("192.0.2.2"));
        // An IPv4 address in IPv6 notation is that IPv4 address, not one network with all others.
        assertThat(address("::1", "::1", "::ffff:192.0.2.1")).isEqualTo("192.0.2.1");
        assertThat(ClientAddress.visitor(null)).isNull();
    }
    @Test void aMissingRepeatedOrMalformedHeaderFromTheProxyGivesNoAddress() {
        assertThat(address("127.0.0.1", "127.0.0.1")).isNull();
        assertThat(address("127.0.0.1", "127.0.0.1", "192.0.2.1", "192.0.2.1")).isNull();
        for (String value : new String[]{"", " ", "unknown", "localhost", "192.0.2.1, 192.0.2.2", "192.0.2.1:80", "192.0.2.0/24", "x".repeat(500)}) {
            assertThat(address("127.0.0.1", "127.0.0.1", value)).as(value).isNull();
        }
    }
}
