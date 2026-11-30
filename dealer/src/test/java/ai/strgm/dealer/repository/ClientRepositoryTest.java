package ai.strgm.dealer.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ClientUpdate;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.types.ClientName;
import ai.strgm.types.Priority;
import java.time.Instant;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** DEALER's clients table, on a real PostgreSQL with DEALER's migrations applied. */
class ClientRepositoryTest {
    /** Whole seconds: PostgreSQL keeps a timestamp to the microsecond. */
    private static final Instant CREATED_AT = Instant.parse("2026-11-30T03:00:00Z");
    private static final Instant UPDATED_AT = CREATED_AT.plusSeconds(60);
    private static final ApiKeyHash AGENT_A_KEY = ApiKeyHash.of("dk_agent-a");
    private static final ApiKeyHash AGENT_B_KEY = ApiKeyHash.of("dk_agent-b");
    private static final ManagedClient AGENT_A = managedClient("agent-a", 50, true);
    private static final ManagedClient AGENT_B = managedClient("agent-b", 60, false);

    private final ClientRepository clientRepository = new ClientRepository(TestDatabase.dslContext());

    @BeforeEach
    void startsFromAnEmptyTable() {
        TestDatabase.reset();
    }

    private static ManagedClient managedClient(
            final String name,
            final int priority,
            final boolean externalRouting
    ) {
        return new ManagedClient(new Client(new ClientName(name), new Priority(priority), externalRouting), ClientState.ACTIVE,
                CREATED_AT, CREATED_AT);
    }

    @Test
    void anInsertedClientIsFoundByItsNameAndByItsKeysHash() {
        assertThat(clientRepository.insert(AGENT_A, AGENT_A_KEY)).isTrue();

        assertThat(clientRepository.find(new ClientName("agent-a"))).contains(AGENT_A);
        assertThat(clientRepository.findByApiKeyHash(AGENT_A_KEY)).contains(AGENT_A);
    }

    @Test
    void aClientWithATakenNameIsntInsertedAndTheFirstStaysAsItWas() {
        clientRepository.insert(AGENT_A, AGENT_A_KEY);

        assertThat(clientRepository.insert(managedClient("agent-a", 90, false), AGENT_B_KEY)).isFalse();
        assertThat(clientRepository.find(new ClientName("agent-a"))).contains(AGENT_A);
        assertThat(clientRepository.findByApiKeyHash(AGENT_B_KEY)).isEmpty();
    }

    /** Each client's key is its own: a second client can't be given the first one's. */
    @Test
    void twoClientsCantShareAKey() {
        clientRepository.insert(AGENT_A, AGENT_A_KEY);

        assertThatThrownBy(() -> clientRepository.insert(AGENT_B, AGENT_A_KEY)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void anUnknownNameOrKeyFindsNoClient() {
        clientRepository.insert(AGENT_A, AGENT_A_KEY);

        assertThat(clientRepository.find(new ClientName("agent-z"))).isEmpty();
        assertThat(clientRepository.findByApiKeyHash(AGENT_B_KEY)).isEmpty();
    }

    @Test
    void everyClientIsListedByName() {
        clientRepository.insert(AGENT_B, AGENT_B_KEY);
        clientRepository.insert(AGENT_A, AGENT_A_KEY);

        assertThat(clientRepository.findAll()).containsExactly(AGENT_A, AGENT_B);
    }

    @Test
    void anEmptyTableListsNoClient() {
        assertThat(clientRepository.findAll()).isEmpty();
    }

    @Test
    void anUpdateChangesTheFieldsItSetsAndWhenTheClientChanged() {
        clientRepository.insert(AGENT_A, AGENT_A_KEY);

        final var updated = clientRepository.update(new ClientName("agent-a"), new ClientUpdate(new Priority(70), false, ClientState.DISABLED),
                UPDATED_AT);

        final var expected = new ManagedClient(new Client(new ClientName("agent-a"), new Priority(70), false), ClientState.DISABLED,
                CREATED_AT, UPDATED_AT);
        assertThat(updated).contains(expected);
        assertThat(clientRepository.find(new ClientName("agent-a"))).contains(expected);
    }

    @Test
    void anUpdateLeavesTheFieldsItDoesntSetAsTheyAre() {
        clientRepository.insert(AGENT_A, AGENT_A_KEY);

        assertThat(clientRepository.update(new ClientName("agent-a"), new ClientUpdate(null, null, ClientState.DISABLED), UPDATED_AT))
                .contains(new ManagedClient(AGENT_A.client(), ClientState.DISABLED, CREATED_AT, UPDATED_AT));
        assertThat(clientRepository.update(new ClientName("agent-a"), new ClientUpdate(new Priority(90), null, null), UPDATED_AT))
                .map(ManagedClient::client)
                .contains(new Client(new ClientName("agent-a"), new Priority(90), true));
        assertThat(clientRepository.update(new ClientName("agent-a"), new ClientUpdate(null, false, null), UPDATED_AT))
                .map(ManagedClient::client)
                .contains(new Client(new ClientName("agent-a"), new Priority(90), false));
    }

    @Test
    void anUpdateOfAnUnknownClientChangesNothing() {
        clientRepository.insert(AGENT_A, AGENT_A_KEY);

        assertThat(clientRepository.update(new ClientName("agent-z"), new ClientUpdate(new Priority(70), null, null), UPDATED_AT)).isEmpty();
        assertThat(clientRepository.findAll()).containsExactly(AGENT_A);
    }

    @Test
    void aNewKeyReplacesTheOldOne() {
        clientRepository.insert(AGENT_A, AGENT_A_KEY);
        final var newKey = ApiKeyHash.of("dk_agent-a-new");

        assertThat(clientRepository.replaceApiKey(new ClientName("agent-a"), newKey, UPDATED_AT))
                .contains(new ManagedClient(AGENT_A.client(), ClientState.ACTIVE, CREATED_AT, UPDATED_AT));
        assertThat(clientRepository.findByApiKeyHash(newKey)).map(ManagedClient::client).contains(AGENT_A.client());
        assertThat(clientRepository.findByApiKeyHash(AGENT_A_KEY)).isEmpty();
    }

    @Test
    void aNewKeyForAnUnknownClientChangesNothing() {
        assertThat(clientRepository.replaceApiKey(new ClientName("agent-z"), AGENT_B_KEY, UPDATED_AT)).isEmpty();
        assertThat(clientRepository.findByApiKeyHash(AGENT_B_KEY)).isEmpty();
    }
}
