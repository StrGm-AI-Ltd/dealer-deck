package com.strgmai.worker.host;

import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.LinkState;
import com.strgmai.worker.service.HostInterfaces;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The host's interfaces, as the JDK reads them. {@code NetworkInterface.getByInetAddress} returns null when no
 * interface has the address, and its answer may be a snapshot, so each call asks again. A loopback address, the host's
 * address for itself, reads as down, since no other board can reach it (D429).
 */
@Component
public class JdkHostInterfaces implements HostInterfaces {
    private static final Logger log = LoggerFactory.getLogger(JdkHostInterfaces.class);

    private final InterfaceReader interfaceReader;

    public JdkHostInterfaces() {
        this(JdkHostInterfaces::readLinkState);
    }

    /** The host's interfaces, as {@code interfaceReader} reads them: a test's stand-in for the JDK. */
    JdkHostInterfaces(final InterfaceReader interfaceReader) {
        this.interfaceReader = interfaceReader;
    }

    @Override
    public LinkState linkStateOf(final IpAddress linkAddress) {
        try {
            if (linkAddress.isLoopback()) {
                return DOWN;
            }
            // an address literal is parsed, never looked up
            return interfaceReader.linkStateOf(InetAddress.getByName(linkAddress.value()));
        } catch (IOException exception) {
            log.warn(
                    "The host's interfaces can't be read, so link address {} counts as down",
                    linkAddress,
                    exception
            );
            return DOWN;
        }
    }

    /** Whether an interface that is up holds {@code address}, as the JDK reads the host's interfaces. */
    static LinkState readLinkState(final InetAddress address) throws SocketException {
        final var linkInterface = NetworkInterface.getByInetAddress(address);
        return linkInterface != null && linkInterface.isUp() ? UP : DOWN;
    }

    /** Reads whether an interface that is up holds an address. */
    @FunctionalInterface
    interface InterfaceReader {
        LinkState linkStateOf(InetAddress address) throws SocketException;
    }
}
