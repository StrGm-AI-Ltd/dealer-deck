package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * An IPv4 or IPv6 address, written as a literal, never as a host name. The address is where a worker's servers listen:
 * on the LAN, or on the link between the boards. Checking an address never looks up a name. Creating one in another
 * form throws. For example, {@code 192.0.2.11}.
 */
public record IpAddress(String value) implements MicroType<String> {
    /**
     * Four decimal numbers from 0 to 255, without leading zeros. Some parsers read a number with a leading zero as
     * octal.
     */
    private static final Pattern IPV4 = Pattern.compile(
            "^((25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])\\.){3}(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])$"
    );
    /**
     * What an IPv6 literal can start with and hold. If a string starts this way and has a colon, the JDK parses the
     * string and never looks it up.
     */
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("^[0-9A-Fa-f:][0-9A-Fa-f:.]*$");

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public IpAddress {
        requireNonNull(value, "value");
        if (!IPV4.matcher(value).matches() && !isIpv6Literal(value)) {
            throw new IllegalArgumentException(
                    "An IP address must be an IPv4 or IPv6 literal, not " + value
            );
        }
    }

    private static boolean isIpv6Literal(final String value) {
        if (!value.contains(":") || !IPV6_CHARACTERS.matcher(value).matches()) {
            return false;
        }
        try {
            InetAddress.getByName(value);
            return true;
        } catch (UnknownHostException exception) {
            // the expected answer for a string that isn't a valid IPv6 literal. The pattern above keeps such a string
            // from a lookup.
            return false;
        }
    }

    /**
     * Whether it's a loopback address, the host's address for itself, which no other host can reach. A literal is
     * parsed, never looked up, so the JDK can't fail to resolve it.
     */
    public boolean isLoopback() {
        try {
            return InetAddress.getByName(value).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            throw new IllegalStateException("A checked literal didn't parse: " + value, exception);
        }
    }

    /** Whether it's an IPv6 address, which goes in brackets before a port. */
    public boolean isIpv6() {
        return value.contains(":");
    }

    @Override
    public String toString() {
        return value;
    }
}
