package ai.strgm.dealer.model;

/**
 * A client, with the API key just issued to it: the only time DEALER has the key itself, rather than its
 * {@link ApiKeyHash}. The response that carries it is the only time the key is shown.
 */
public record IssuedKey(ManagedClient managedClient, String apiKey) {
}
