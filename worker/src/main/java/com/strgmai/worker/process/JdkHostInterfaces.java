package com.strgmai.worker.process;

import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.LinkState;
import com.strgmai.worker.service.HostInterfaces;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The host's interfaces, as the JDK reads them. {@code NetworkInterface.getByInetAddress} returns null when no
 * interface has the address, and its answer may be a snapshot, so each call asks again.
 */
@Component
public class JdkHostInterfaces implements HostInterfaces {
    private static final Logger log = LoggerFactory.getLogger(JdkHostInterfaces.class);

    @Override
    public LinkState linkStateOf(final IpAddress linkAddress) {
        try {
            // an address literal is parsed, never looked up
            final var address = InetAddress.getByName(linkAddress.value());
            final var linkInterface = NetworkInterface.getByInetAddress(address);
            return linkInterface != null && linkInterface.isUp() ? UP : DOWN;
        } catch (IOException exception) {
            log.warn(
                    "The host's interfaces can't be read, so link address {} counts as down",
                    linkAddress,
                    exception
            );
            return DOWN;
        }
    }
}
