package com.strgmai.worker.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.IpAddress;
import org.junit.jupiter.api.Test;

/** A link that is down names its fix: the setting for a loopback address, an interface otherwise (D429). */
class LinkDownExceptionTest {
    @Test
    void aLoopbackAddressNamesTheSettingToFix() {
        assertThat(new LinkDownException(new IpAddress("127.0.0.1")))
                .hasMessage("This worker's link address 127.0.0.1 is a loopback address, "
                        + "which no other board can reach (set worker.link.address, WORKER_LINK_ADDRESS, "
                        + "to the board's address on the link), so it takes no part in a split");
    }

    @Test
    void anyOtherAddressNamesItsInterface() {
        assertThat(new LinkDownException(new IpAddress("10.0.0.1")))
                .hasMessage("This worker's link address 10.0.0.1 is on no interface that is up, "
                        + "so it takes no part in a split");
    }
}
