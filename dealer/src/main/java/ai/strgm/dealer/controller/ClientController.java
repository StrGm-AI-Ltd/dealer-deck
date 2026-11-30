package ai.strgm.dealer.controller;

import ai.strgm.dealer.api.model.ClientAccount;
import ai.strgm.dealer.api.model.ClientAccountList;
import ai.strgm.dealer.api.model.ClientChanges;
import ai.strgm.dealer.api.model.IssuedApiKey;
import ai.strgm.dealer.api.model.NewClient;
import ai.strgm.dealer.api.server.ClientsApi;
import ai.strgm.dealer.mapper.DealerApiMapper;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ClientUpdate;
import ai.strgm.dealer.service.ClientService;
import ai.strgm.types.ClientName;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** The client management API, for DEALER's operator, behind the admin key (the security package's {@code AuthFilter}). */
@RestController
public class ClientController implements ClientsApi {
    private final ClientService clientService;

    public ClientController(final ClientService clientService) {
        this.clientService = clientService;
    }

    @Override
    public ResponseEntity<IssuedApiKey> createClient(final NewClient newClient) {
        final var client = new Client(newClient.getName(), newClient.getPriority(), Boolean.TRUE.equals(newClient.getExternalRouting()));
        final var issuedKey = clientService.create(client);
        return ResponseEntity.created(URI.create("/admin/clients/" + client.name()))
                .body(DealerApiMapper.issuedApiKey(issuedKey));
    }

    @Override
    public ResponseEntity<ClientAccountList> listClients() {
        return ResponseEntity.ok(DealerApiMapper.clientAccountList(clientService.clients()));
    }

    @Override
    public ResponseEntity<ClientAccount> getClient(final ClientName name) {
        return ResponseEntity.ok(DealerApiMapper.clientAccount(clientService.client(name)));
    }

    @Override
    public ResponseEntity<ClientAccount> updateClient(final ClientName name, final ClientChanges clientChanges) {
        final var update = new ClientUpdate(clientChanges.getPriority(), clientChanges.getExternalRouting(), clientChanges.getState());
        return ResponseEntity.ok(DealerApiMapper.clientAccount(clientService.update(name, update)));
    }

    @Override
    public ResponseEntity<IssuedApiKey> issueApiKey(final ClientName name) {
        return ResponseEntity.ok(DealerApiMapper.issuedApiKey(clientService.issueApiKey(name)));
    }
}
