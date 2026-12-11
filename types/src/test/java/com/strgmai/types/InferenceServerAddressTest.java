package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An inference server's address is a host and a port, as worker.yaml writes it: never a URL. */
class InferenceServerAddressTest {
    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.11:8100", "board-2:50052", "localhost:1", "[2001:db8::1]:65535"})
    void aHostAndAPortIsAnAddress(final String value) {
        assertThat(new InferenceServerAddress(value)).hasToString(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.11", "http://192.0.2.11:8100", "192.0.2.11:0", "192.0.2.11:65536", "192.0.2.11:99999", ":8100", "2001:db8::1:8100",
            "192.0.2.11:8100/v1", " 192.0.2.11:8100", ""})
    void anythingElseIsRefused(final String value) {
        assertThatThrownBy(() -> new InferenceServerAddress(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("An inference server's address must be a host and a port from 1 to 65535, not " + value);
    }

    @Test
    void anAddressIsBuiltFromAHostAndAPortBracketingIpv6() {
        assertThat(InferenceServerAddress.of("192.0.2.11", 8100)).isEqualTo(new InferenceServerAddress("192.0.2.11:8100"));
        assertThat(InferenceServerAddress.of("2001:db8::1", 8100)).isEqualTo(new InferenceServerAddress("[2001:db8::1]:8100"));
        assertThat(InferenceServerAddress.of("[2001:db8::1]", 8100)).isEqualTo(new InferenceServerAddress("[2001:db8::1]:8100"));
    }
}
