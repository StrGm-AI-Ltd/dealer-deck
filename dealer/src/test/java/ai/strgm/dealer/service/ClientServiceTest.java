package ai.strgm.dealer.service;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static ai.strgm.dealer.DealerFixtures.AGENT_B;
import static ai.strgm.dealer.DealerFixtures.VIP;
import static java.time.Instant.now;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.repository.ClientRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Whose API key a request presents, and which clients may send requests, with the clients table stood in for. */
class ClientServiceTest {
    private final ClientRepository clientRepository = mock(ClientRepository.class);
    private final ClientService clientService = new ClientService(clientRepository);

    private static ManagedClient managedClient(final Client client, final ClientState state) {
        return new ManagedClient(client, state, now(), now());
    }

    @Test
    void anActiveClientsKeyIsLookedUpByItsHashAndGetsIn() {
        when(clientRepository.findByApiKeyHash(ApiKeyHash.of("key-agent-a"))).thenReturn(Optional.of(managedClient(AGENT_A, ClientState.ACTIVE)));

        assertThat(clientService.authenticate("key-agent-a")).contains(AGENT_A);
    }

    @Test
    void aDisabledClientsKeyDoesntGetIn() {
        when(clientRepository.findByApiKeyHash(ApiKeyHash.of("key-agent-a"))).thenReturn(Optional.of(managedClient(AGENT_A, ClientState.DISABLED)));

        assertThat(clientService.authenticate("key-agent-a")).isEmpty();
    }

    @Test
    void aKeyDealerDoesntKnowDoesntGetIn() {
        when(clientRepository.findByApiKeyHash(any())).thenReturn(Optional.empty());

        assertThat(clientService.authenticate("key-nobody")).isEmpty();
    }

    @Test
    void noKeyDoesntGetInAndIsntLookedUp() {
        assertThat(clientService.authenticate(null)).isEmpty();
        verify(clientRepository, never()).findByApiKeyHash(any());
    }

    @Test
    void theActiveClientsAreTheOnesWhoseKeysGetIn() {
        when(clientRepository.findAll()).thenReturn(List.of(
                managedClient(AGENT_A, ClientState.ACTIVE),
                managedClient(AGENT_B, ClientState.DISABLED),
                managedClient(VIP, ClientState.ACTIVE)));

        assertThat(clientService.activeClients()).containsExactly(AGENT_A, VIP);
    }
}
