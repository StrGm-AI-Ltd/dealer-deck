package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.regex.Pattern;

/**
 * The host and port an inference server listens on: a main instance's HTTP server, or a helper's llama.cpp RPC server,
 * which takes no scheme. An IPv6 host goes in brackets. Creating one in another form, or with a port outside 1 to 65535,
 * throws. For example, {@code 192.0.2.11:8100}.
 */
public record InferenceServerAddress(String value) implements MicroType<String> {
    /** worker.yaml's pattern: a host name, an IPv4 address or a bracketed IPv6 one, then a colon and the port. */
    private static final Pattern HOST_AND_PORT = Pattern.compile("^(\\[[0-9A-Fa-f:.]+\\]|[A-Za-z0-9.-]+):([0-9]{1,5})$");
    private static final int MAX_PORT = 65_535;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public InferenceServerAddress {
        requireNonNull(value, "value");
        final var hostAndPort = HOST_AND_PORT.matcher(value);
        if (!hostAndPort.matches() || Integer.parseInt(hostAndPort.group(2)) == 0 || Integer.parseInt(hostAndPort.group(2)) > MAX_PORT) {
            throw new IllegalArgumentException("An inference server's address must be a host and a port from 1 to " + MAX_PORT + ", not " + value);
        }
    }

    /** The address of {@code port} on {@code host}, bracketing an IPv6 host. */
    public static InferenceServerAddress of(final String host, final int port) {
        final var bracketedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return new InferenceServerAddress(bracketedHost + ":" + port);
    }

    @Override
    public String toString() {
        return value;
    }
}
