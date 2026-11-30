package ai.strgm.dealer.service;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static ai.strgm.dealer.DealerFixtures.AGENT_B;
import static ai.strgm.dealer.DealerFixtures.VIP;
import static java.time.Instant.now;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.exception.ClientNameTakenException;
import ai.strgm.dealer.exception.UnknownClientException;
import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ClientUpdate;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.repository.ClientRepository;
import ai.strgm.types.ClientName;
import ai.strgm.types.Priority;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Whose API key a request presents, which clients may send requests, and the operator's management of them, with the
 * clients table stood in for.
 */
class ClientServiceTest {
    /** {@code dk_} and 32 random bytes in base64url, without padding. */
    private static final String API_KEY_FORMAT = "dk_[A-Za-z0-9_-]{43}";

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

    @Test
    void aNewClientIsActiveAndItsKeyIsStoredOnlyAsItsHash() {
        when(clientRepository.insert(any(), any())).thenReturn(true);

        final var issuedKey = clientService.create(AGENT_A);

        assertThat(issuedKey.apiKey()).matches(API_KEY_FORMAT);
        assertThat(issuedKey.managedClient().client()).isEqualTo(AGENT_A);
        assertThat(issuedKey.managedClient().state()).isEqualTo(ClientState.ACTIVE);
        assertThat(issuedKey.managedClient().updatedAt()).isEqualTo(issuedKey.managedClient().createdAt());
        verify(clientRepository).insert(issuedKey.managedClient(), ApiKeyHash.of(issuedKey.apiKey()));
    }

    @Test
    void everyKeyIsNew() {
        when(clientRepository.insert(any(), any())).thenReturn(true);

        assertThat(clientService.create(AGENT_A).apiKey()).isNotEqualTo(clientService.create(AGENT_B).apiKey());
    }

    @Test
    void aTakenNameIsRefused() {
        when(clientRepository.insert(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> clientService.create(AGENT_A))
                .isInstanceOf(ClientNameTakenException.class)
                .hasMessage("A client named agent-a exists already");
    }

    @Test
    void theClientsAreEveryClientTheTableHas() {
        final var clients = List.of(managedClient(AGENT_A, ClientState.ACTIVE), managedClient(AGENT_B, ClientState.DISABLED));
        when(clientRepository.findAll()).thenReturn(clients);

        assertThat(clientService.clients()).isEqualTo(clients);
    }

    @Test
    void aClientIsFoundByItsNameOrIsUnknown() {
        final var agentA = managedClient(AGENT_A, ClientState.ACTIVE);
        when(clientRepository.find(AGENT_A.name())).thenReturn(Optional.of(agentA));
        when(clientRepository.find(new ClientName("agent-z"))).thenReturn(Optional.empty());

        assertThat(clientService.client(AGENT_A.name())).isEqualTo(agentA);
        assertThatThrownBy(() -> clientService.client(new ClientName("agent-z")))
                .isInstanceOf(UnknownClientException.class)
                .hasMessage("Unknown client: agent-z");
    }

    @Test
    void anUpdateIsPassedOnWithTheTimeOfTheChange() {
        final var update = new ClientUpdate(new Priority(70), null, ClientState.DISABLED);
        final var disabled = managedClient(AGENT_A, ClientState.DISABLED);
        when(clientRepository.update(eq(AGENT_A.name()), eq(update), any())).thenReturn(Optional.of(disabled));

        assertThat(clientService.update(AGENT_A.name(), update)).isEqualTo(disabled);
    }

    @Test
    void anUpdateOfAnUnknownClientIsRefused() {
        when(clientRepository.update(any(), any(), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> clientService.update(new ClientName("agent-z"), new ClientUpdate(null, true, null)))
                .isInstanceOf(UnknownClientException.class);
    }

    @Test
    void aNewKeyReplacesTheOldOneAndOnlyItsHashIsStored() {
        final var agentA = managedClient(AGENT_A, ClientState.ACTIVE);
        final var hash = ArgumentCaptor.forClass(ApiKeyHash.class);
        when(clientRepository.replaceApiKey(eq(AGENT_A.name()), hash.capture(), any())).thenReturn(Optional.of(agentA));

        final var issuedKey = clientService.issueApiKey(AGENT_A.name());

        assertThat(issuedKey.managedClient()).isEqualTo(agentA);
        assertThat(issuedKey.apiKey()).matches(API_KEY_FORMAT);
        assertThat(hash.getValue()).isEqualTo(ApiKeyHash.of(issuedKey.apiKey()));
    }

    @Test
    void aNewKeyForAnUnknownClientIsRefused() {
        when(clientRepository.replaceApiKey(any(), any(), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> clientService.issueApiKey(new ClientName("agent-z"))).isInstanceOf(UnknownClientException.class);
    }
}
