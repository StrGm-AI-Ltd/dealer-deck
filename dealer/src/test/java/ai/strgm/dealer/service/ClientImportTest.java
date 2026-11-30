package ai.strgm.dealer.service;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static ai.strgm.dealer.DealerFixtures.VIP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.config.DealerProperties.ClientConfig;
import ai.strgm.dealer.config.DealerProperties.Timeouts;
import ai.strgm.dealer.config.DealerProperties.Timers;
import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.repository.ClientRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** The clients DEALER's configuration lists, imported into its database at startup. */
@ExtendWith(OutputCaptureExtension.class)
class ClientImportTest {
    private static final ClientConfig AGENT_A_CONFIG = new ClientConfig(AGENT_A.name(), "key-agent-a", AGENT_A.priority(), AGENT_A.externalRouting());
    private static final ClientConfig VIP_CONFIG = new ClientConfig(VIP.name(), "key-vip", VIP.priority(), VIP.externalRouting());

    private final ClientRepository clientRepository = mock(ClientRepository.class);

    private ClientImport clientImport(final List<ClientConfig> clientConfigs) {
        return new ClientImport(clientRepository, new DealerProperties("metrics-key", "", new Timers(15, 10, 90, 150, 500, 1000, 5),
                new Timeouts(2, 10, 5, 5), 50, clientConfigs, List.of()));
    }

    @Test
    void eachConfiguredClientIsInsertedActiveWithItsKeyHashed(final CapturedOutput output) {
        when(clientRepository.insert(any(), any())).thenReturn(true);

        clientImport(List.of(AGENT_A_CONFIG, VIP_CONFIG)).afterPropertiesSet();

        final var inserted = ArgumentCaptor.forClass(ManagedClient.class);
        verify(clientRepository).insert(inserted.capture(), eq(ApiKeyHash.of("key-agent-a")));
        verify(clientRepository).insert(inserted.capture(), eq(ApiKeyHash.of("key-vip")));
        assertThat(inserted.getAllValues())
                .extracting(ManagedClient::client)
                .containsExactly(AGENT_A, VIP);
        assertThat(inserted.getAllValues())
                .extracting(ManagedClient::state)
                .containsOnly(ClientState.ACTIVE);
        final var first = inserted.getAllValues().getFirst();
        assertThat(first.updatedAt()).isEqualTo(first.createdAt());
        assertThat(output).contains("Imported client agent-a from the configuration").contains("Imported client vip from the configuration");
    }

    /** The table keeps what it says, so what the client management API changes outlasts a restart. */
    @Test
    void aClientTheDatabaseHasAlreadyIsLeftAsItIs(final CapturedOutput output) {
        when(clientRepository.insert(any(), any())).thenReturn(false);

        clientImport(List.of(AGENT_A_CONFIG)).afterPropertiesSet();

        verify(clientRepository, times(1)).insert(any(), any());
        assertThat(output).doesNotContain("Imported client agent-a");
    }

    @Test
    void aConfigurationWithoutClientsImportsNothing() {
        clientImport(List.of()).afterPropertiesSet();

        verify(clientRepository, times(0)).insert(any(), any());
    }
}
