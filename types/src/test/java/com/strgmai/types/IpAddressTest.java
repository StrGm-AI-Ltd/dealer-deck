package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An IP address is an IPv4 or IPv6 literal, never a host name. Checking an address never looks up a host name. */
class IpAddressTest {
    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.11", "10.0.0.1", "0.0.0.0", "255.255.255.255", "2001:db8::1", "::1", "::ffff:192.0.2.11"})
    void aLiteralIsAnIpAddress(final String value) {
        assertThat(new IpAddress(value)).hasToString(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"board-1", "localhost", "192.0.2", "192.0.2.256", "192.0.02.11", "1.2.3.4.5", "192.0.2.11:8100", "[2001:db8::1]", "2001:db8::g",
            "abc", "fe80::1%nosuchinterface0", " 10.0.0.1", ""})
    void anythingElseIsRefused(final String value) {
        assertThatThrownBy(() -> new IpAddress(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("An IP address must be an IPv4 or IPv6 literal, not " + value);
    }

    @Test
    void onlyAnIpv6AddressSaysSo() {
        assertThat(new IpAddress("2001:db8::1").isIpv6()).isTrue();
        assertThat(new IpAddress("192.0.2.11").isIpv6()).isFalse();
    }

    /** A loopback address is the host's address for itself, in IPv4 or IPv6. */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.1.2.3", "::1"})
    void aLoopbackAddressIsLoopback(final String literal) {
        assertThat(new IpAddress(literal).isLoopback()).isTrue();
    }

    /** An address on a LAN or a link is no loopback address. */
    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.1", "192.0.2.11", "2001:db8::1"})
    void anAddressOnANetworkIsNoLoopback(final String literal) {
        assertThat(new IpAddress(literal).isLoopback()).isFalse();
    }
}
