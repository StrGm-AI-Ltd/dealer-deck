package com.strgmai.worker.process;

import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.IpAddress;
import org.junit.jupiter.api.Test;

/** The host's real interfaces, as the JDK reads them (D429). */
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
}
