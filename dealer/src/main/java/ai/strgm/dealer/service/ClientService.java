package ai.strgm.dealer.service;

import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.repository.ClientRepository;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** DEALER's clients: whose API key a request presents, and which clients may send requests. */
@Service
public class ClientService {
    private final ClientRepository clientRepository;

    public ClientService(final ClientRepository clientRepository) {
        this.clientRepository = clientRepository;
    }

    /** The active client whose API key this is; empty for no key, a key DEALER doesn't know, or a disabled client's. */
    public Optional<Client> authenticate(final @Nullable String apiKey) {
        if (apiKey == null) {
            return Optional.empty();
        }
        return clientRepository.findByApiKeyHash(ApiKeyHash.of(apiKey))
                .filter(ManagedClient::active)
                .map(ManagedClient::client);
    }

    /** The clients whose keys get in, by name. */
    public List<Client> activeClients() {
        return clientRepository.findAll().stream()
                .filter(ManagedClient::active)
                .map(ManagedClient::client)
                .toList();
    }
}
