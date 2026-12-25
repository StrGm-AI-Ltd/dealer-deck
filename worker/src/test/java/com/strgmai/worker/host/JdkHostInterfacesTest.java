package com.strgmai.worker.host;

import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.IpAddress;
import java.net.InetAddress;
import java.net.SocketException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** The host's real interfaces, as the JDK reads them, and stand-ins for a host's interfaces (D429). */
@ExtendWith(OutputCaptureExtension.class)
class JdkHostInterfacesTest {
    private final JdkHostInterfaces hostInterfaces = new JdkHostInterfaces();

    /** The JDK's own reading: the loopback interface is up on every host, and it holds the loopback address. */
    @Test
    void theJdkReadsAnInterfaceThatIsUpAsUp() throws SocketException {
        assertThat(JdkHostInterfaces.readLinkState(InetAddress.getLoopbackAddress())).isEqualTo(UP);
    }

    /** An address that isn't loopback is as the host's interfaces say. */
    @Test
    void anAddressThatIsntLoopbackIsAsTheInterfacesSay() {
        final var interfacesThatAreUp = new JdkHostInterfaces(address -> UP);

        assertThat(interfacesThatAreUp.linkStateOf(new IpAddress("10.0.0.1"))).isEqualTo(UP);
    }

    /**
     * A loopback address is the host's address for itself, so no other board can reach it. It's down, though the
     * loopback interface is up on every host, and the host's interfaces aren't asked.
     */
    @Test
    void aLoopbackAddressIsDown() {
        final var interfacesThatAreUp = new JdkHostInterfaces(address -> UP);

        assertThat(interfacesThatAreUp.linkStateOf(new IpAddress("127.0.0.1"))).isEqualTo(DOWN);
        assertThat(hostInterfaces.linkStateOf(new IpAddress("::1"))).isEqualTo(DOWN);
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
