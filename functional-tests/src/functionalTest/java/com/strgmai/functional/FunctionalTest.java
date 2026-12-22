package com.strgmai.functional;

import static java.util.UUID.randomUUID;

import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;

/**
 * Every functional test runs against one stack, which starts with the first test. Each test starts from a clean
 * provider.
 */
abstract class FunctionalTest {
    static final DealerDeckStack STACK = DealerDeckStack.stack();

    @BeforeEach
    void resetTheProviderAndTheConnections() throws IOException {
        STACK.provider().resetMappings();
        STACK.provider().resetRequests();
        STACK.providerProxy().enable();
        STACK.deckOpenAiProxy().enable();
    }

    /** A session id that no other test uses, so tests don't share leases. */
    static String newSessionId() {
        return "s-" + randomUUID();
    }
}
