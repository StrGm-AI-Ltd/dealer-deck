package ai.strgm.dealer.controller;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.OK;

import ai.strgm.dealer.api.model.ClientChanges;
import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.api.model.NewClient;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ClientUpdate;
import ai.strgm.dealer.model.IssuedKey;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.service.ClientService;
import ai.strgm.types.ClientName;
import ai.strgm.types.Priority;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The client management API's responses, with the client service stood in for. */
class ClientControllerTest {
    private static final Instant CREATED_AT = Instant.parse("2026-11-30T03:00:00Z");
    private static final Instant UPDATED_AT = CREATED_AT.plusSeconds(60);
    private static final ClientName AGENT_C = new ClientName("agent-c");
    private static final Client AGENT_C_CLIENT = new Client(AGENT_C, new Priority(60), false);
    private static final ManagedClient AGENT_C_ACTIVE = new ManagedClient(AGENT_C_CLIENT, ClientState.ACTIVE, CREATED_AT, CREATED_AT);

    private final ClientService clientService = mock(ClientService.class);
    private final ClientController clientController = new ClientController(clientService);

    @Test
    void aCreatedClientIsAt201WithItsLocationItsKeyAndItsTimesInUnixSeconds() {
        when(clientService.create(AGENT_C_CLIENT)).thenReturn(new IssuedKey(AGENT_C_ACTIVE, "dk_key"));

        final var response = clientController.createClient(new NewClient(AGENT_C, new Priority(60)));

        assertThat(response.getStatusCode()).isEqualTo(CREATED);
        assertThat(response.getHeaders().getLocation()).hasToString("/admin/clients/agent-c");
        final var issued = response.getBody();
        assertThat(issued).isNotNull();
        assertThat(issued.getApiKey()).isEqualTo("dk_key");
        assertThat(issued.getClient().getName()).isEqualTo(AGENT_C);
        assertThat(issued.getClient().getExternalRouting()).isFalse();
        assertThat(issued.getClient().getState()).isEqualTo(ClientState.ACTIVE);
        assertThat(issued.getClient().getCreatedAt()).isEqualTo(CREATED_AT.getEpochSecond());
    }

    @Test
    void aNewClientAllowedExternalRoutingAsksForIt() {
        final var withExternalRouting = new Client(AGENT_C, new Priority(60), true);
        when(clientService.create(withExternalRouting)).thenReturn(new IssuedKey(
                new ManagedClient(withExternalRouting, ClientState.ACTIVE, CREATED_AT, CREATED_AT), "dk_key"));

        final var newClient = new NewClient(AGENT_C, new Priority(60));
        newClient.setExternalRouting(true);
        final var response = clientController.createClient(newClient);

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getClient().getExternalRouting()).isTrue();
    }

    @Test
    void theClientsAreListedAsTheServiceGivesThem() {
        final var agentA = new ManagedClient(AGENT_A, ClientState.ACTIVE, CREATED_AT, CREATED_AT);
        when(clientService.clients()).thenReturn(List.of(agentA, AGENT_C_ACTIVE));

        final var response = clientController.listClients();

        assertThat(response.getStatusCode()).isEqualTo(OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getClients())
                .extracting(clientAccount -> clientAccount.getName().value())
                .containsExactly("agent-a", "agent-c");
    }

    @Test
    void aClientIsReturnedByItsName() {
        when(clientService.client(AGENT_C)).thenReturn(AGENT_C_ACTIVE);

        final var response = clientController.getClient(AGENT_C);

        assertThat(response.getStatusCode()).isEqualTo(OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getPriority()).isEqualTo(new Priority(60));
    }

    @Test
    void theChangesAreAnUpdateOfTheFieldsTheBodySets() {
        final var disabled = new ManagedClient(AGENT_C_CLIENT, ClientState.DISABLED, CREATED_AT, UPDATED_AT);
        when(clientService.update(AGENT_C, new ClientUpdate(null, null, ClientState.DISABLED))).thenReturn(disabled);

        final var response = clientController.updateClient(AGENT_C, new ClientChanges().state(ClientState.DISABLED));

        assertThat(response.getStatusCode()).isEqualTo(OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getState()).isEqualTo(ClientState.DISABLED);
        assertThat(response.getBody().getUpdatedAt()).isEqualTo(UPDATED_AT.getEpochSecond());
    }

    @Test
    void aNewKeyIsReturnedWithItsClient() {
        when(clientService.issueApiKey(AGENT_C)).thenReturn(new IssuedKey(AGENT_C_ACTIVE, "dk_new"));

        final var response = clientController.issueApiKey(AGENT_C);

        assertThat(response.getStatusCode()).isEqualTo(OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getApiKey()).isEqualTo("dk_new");
    }
}
