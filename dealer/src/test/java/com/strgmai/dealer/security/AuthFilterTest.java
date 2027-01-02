package com.strgmai.dealer.security;

import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.config.DealerProperties.Timeouts;
import com.strgmai.dealer.config.DealerProperties.Timers;
import com.strgmai.types.ApiKey;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** DEALER's clients have no default (#413), so DEALER says at startup when it has none. */
@ExtendWith(OutputCaptureExtension.class)
class AuthFilterTest {
    private static final String NO_CLIENTS =
            "DEALER has no clients (dealer.clients), so it refuses every chat";

    private static DealerProperties withClients(final List<ClientConfig> clientConfigs) {
        return new DealerProperties(
                new ApiKey("the-metrics-key-of-at-least-32-characters"),
                new Timers(10, 10, 5, 5, 500, 1000, 5, 1000, 30000, 86400),
                new Timeouts(5, 10, 5, 300, 5),
                10,
                clientConfigs,
                List.of()
        );
    }

    /** Without clients, DEALER refuses every chat: the warning explains the 401 that each chat gets. */
    @Test
    void withoutClientsDealerWarnsAtStartup(final CapturedOutput output) {
        new AuthFilter(withClients(List.of()));
        assertThat(output).contains(NO_CLIENTS);
    }

    @Test
    void withAClientDealerDoesntWarn(final CapturedOutput output) {
        new AuthFilter(withClients(List.of(AGENT_A)));
        assertThat(output).doesNotContain(NO_CLIENTS);
    }
}
