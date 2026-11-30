package ai.strgm.dealer.service;

import static java.time.Instant.now;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.repository.ClientRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Imports the clients DEALER's configuration lists ({@code dealer.clients}) into its database as DEALER starts, before
 * its web server takes a request: each client whose name the table doesn't have, active, with its key hashed. A client
 * the table has already keeps what the table says, even if the configuration has changed since, so what the client
 * management API changes outlasts a restart.
 */
@Component
public class ClientImport implements InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(ClientImport.class);

    private final ClientRepository clientRepository;
    private final DealerProperties properties;

    public ClientImport(final ClientRepository clientRepository, final DealerProperties properties) {
        this.clientRepository = clientRepository;
        this.properties = properties;
    }

    @Override
    public void afterPropertiesSet() {
        final var importedAt = now();
        properties.clients().forEach(clientConfig -> {
            final var managedClient = new ManagedClient(clientConfig.client(), ClientState.ACTIVE, importedAt, importedAt);
            if (clientRepository.insert(managedClient, ApiKeyHash.of(clientConfig.key()))) {
                log.info("Imported client {} from the configuration", clientConfig.name());
            } else {
                log.debug("Client {} is in the database already, which keeps it as it is", clientConfig.name());
            }
        });
    }
}
