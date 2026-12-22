package com.strgmai.types;

import static java.lang.Integer.parseInt;
import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.regex.Pattern;

/**
 * The host and port that an inference server listens on. The server is a main instance's HTTP server, or a helper's
 * llama.cpp RPC server. The address has no scheme, because a helper's llama.cpp RPC server takes none.
 *
 * <p>An IPv6 host goes in brackets. Creating an address in another form throws. So does creating one with a port
 * outside 1 to 65535. For example, {@code 192.0.2.11:8100}.
 */
public record InferenceServerAddress(String value) implements MicroType<String> {
    /** worker.yaml's pattern: a host name, an IPv4 address or a bracketed IPv6 one, then a colon and the port. */
    private static final Pattern HOST_AND_PORT = Pattern.compile(
            "^(\\[[0-9A-Fa-f:.]+\\]|[A-Za-z0-9.-]+):([0-9]{1,5})$"
    );
    private static final int MAX_PORT = 65_535;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public InferenceServerAddress {
        requireNonNull(value, "value");
        final var hostAndPort = HOST_AND_PORT.matcher(value);
        if (!hostAndPort.matches() || parseInt(hostAndPort.group(2)) == 0 || parseInt(hostAndPort.group(2)) > MAX_PORT) {
            throw new IllegalArgumentException(
                    "An inference server's address must be a host and a port from 1 to %s, not %s"
                            .formatted(MAX_PORT, value)
            );
        }
    }

    /** The address of {@code port} on {@code host}, bracketing an IPv6 address. */
    public static InferenceServerAddress of(final IpAddress host, final int port) {
        final var bracketedHost = host.isIpv6() ? "[" + host.value() + "]" : host.value();
        return new InferenceServerAddress(bracketedHost + ":" + port);
    }

    @Override
    public String toString() {
        return value;
    }
}
