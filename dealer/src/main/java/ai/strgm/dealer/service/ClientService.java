package ai.strgm.dealer.service;

import static java.time.Instant.now;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.exception.ClientNameTakenException;
import ai.strgm.dealer.exception.UnknownClientException;
import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ClientUpdate;
import ai.strgm.dealer.model.IssuedKey;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.repository.ClientRepository;
import ai.strgm.types.ClientName;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * DEALER's clients: whose API key a request presents, which clients may send requests, and the operator's management of
 * them. A client's key is shown only when it's issued: DEALER keeps only its {@link ApiKeyHash}.
 */
@Service
public class ClientService {
    /** A DEALER key starts with it, so a secret scanner can tell one apart. */
    private static final String API_KEY_PREFIX = "dk_";
    /** 256 random bits, as many as the SHA-256 hash DEALER keeps of the key. */
    private static final int API_KEY_BYTES = 32;

    private final ClientRepository clientRepository;
    private final SecureRandom random = new SecureRandom();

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

    /** Creates a client, active, and issues its API key. */
    public IssuedKey create(final Client client) {
        final var createdAt = now();
        final var managedClient = new ManagedClient(client, ClientState.ACTIVE, createdAt, createdAt);
        final var apiKey = newApiKey();
        if (!clientRepository.insert(managedClient, ApiKeyHash.of(apiKey))) {
            throw new ClientNameTakenException(client.name());
        }
        return new IssuedKey(managedClient, apiKey);
    }

    /** Every client, active and disabled, by name. */
    public List<ManagedClient> clients() {
        return clientRepository.findAll();
    }

    public ManagedClient client(final ClientName name) {
        return clientRepository.find(name)
                .orElseThrow(() -> new UnknownClientException(name));
    }

    /** Changes the fields the update sets; a client set to disabled is refused from its next request on. */
    public ManagedClient update(final ClientName name, final ClientUpdate update) {
        return clientRepository.update(name, update, now())
                .orElseThrow(() -> new UnknownClientException(name));
    }

    /** Issues a client a new API key, which replaces its old one at once. */
    public IssuedKey issueApiKey(final ClientName name) {
        final var apiKey = newApiKey();
        final var managedClient = clientRepository.replaceApiKey(name, ApiKeyHash.of(apiKey), now())
                .orElseThrow(() -> new UnknownClientException(name));
        return new IssuedKey(managedClient, apiKey);
    }

    private String newApiKey() {
        final var bytes = new byte[API_KEY_BYTES];
        random.nextBytes(bytes);
        return API_KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
