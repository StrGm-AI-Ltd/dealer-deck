package com.strgmai.worker.process;

import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.IpAddress;
import java.net.SocketException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** The host's real interfaces, as the JDK reads them, and a host whose interfaces can't be read (D429). */
@ExtendWith(OutputCaptureExtension.class)
class JdkHostInterfacesTest {
    private final JdkHostInterfaces hostInterfaces = new JdkHostInterfaces();

    /** The loopback interface is up on every host, and it holds 127.0.0.1. */
    @Test
    void anAddressOnAnInterfaceThatIsUpIsUp() {
        assertThat(hostInterfaces.linkStateOf(new IpAddress("127.0.0.1"))).isEqualTo(UP);
    }

    /** 192.0.2.250 is in a block kept for documentation (RFC 5737), so no host's interface holds it. */
    @Test
    void anAddressOnNoInterfaceIsDown() {
        assertThat(hostInterfaces.linkStateOf(new IpAddress("192.0.2.250"))).isEqualTo(DOWN);
    }

    /** If the host's interfaces can't be read, the link counts as down, with a warning: the check fails closed. */
    @Test
    void aLinkWhoseInterfacesCantBeReadIsDownWithAWarning(final CapturedOutput output) {
        final var unreadableInterfaces = new JdkHostInterfaces(address -> {
            throw new SocketException("simulated");
        });

        assertThat(unreadableInterfaces.linkStateOf(new IpAddress("10.0.0.1"))).isEqualTo(DOWN);
        assertThat(output.getOut())
                .contains("WARN")
                .contains("The host's interfaces can't be read, so link address 10.0.0.1 "
                        + "counts as down");
    }
}
