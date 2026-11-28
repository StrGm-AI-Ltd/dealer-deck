package ai.strgm.dealer.service;

import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import ai.strgm.dealer.client.DeckRegistry;
import ai.strgm.dealer.exception.DeckStreamFailedException;
import ai.strgm.dealer.model.RequestPlacement;
import ai.strgm.deck.client.model.DeckChatEvent;
import ai.strgm.deck.client.model.DeckChatEvent.Kind;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.ProfileId;
import ai.strgm.types.ServerName;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Function;

/**
 * Relays a chat completion from DECK to the client, once the request is placed on a lease.
 * <ul>
 * <li>A reader thread waits for the lease to be ready, opens the completion on the lease's DECK server, and reads
 * DECK's events. The relay writes them to the client as they arrive, and drops the usage-only chunk the client didn't
 * ask for. When the stream ends, it ends the request on its lease with the usage DECK reported.</li>
 * <li>While DECK sends nothing for the keep-alive interval (a model loading, a long prompt being processed), the relay
 * writes a comment line, which SSE clients ignore. A write fails once the client has gone: the request then ends, and
 * the reader stops and closes DECK's stream.</li>
 * <li>A failure before anything is written is thrown, so the client gets an error status. After that, the status is
 * sent: the relay writes an error event, and the stream ends without {@code [DONE]} (#116).</li>
 * </ul>
 */
public final class ChatRelay {
    /** The comment line written while DECK is silent: SSE clients ignore the lines that start with a colon. */
    private static final byte[] KEEP_ALIVE = ": keep-alive\n\n".getBytes(UTF_8);
    /** How many of DECK's events can wait for a slow client before the reader stops reading DECK. */
    private static final int QUEUED_EVENTS = 16;

    private final RequestPlacement placement;
    private final ChatRequest chatRequest;
    private final Scheduler scheduler;
    private final DeckRegistry decks;
    private final Duration keepAliveInterval;

    ChatRelay(final RequestPlacement placement, final ChatRequest chatRequest, final Scheduler scheduler, final DeckRegistry decks,
            final Duration keepAliveInterval) {
        this.placement = placement;
        this.chatRequest = chatRequest;
        this.scheduler = scheduler;
        this.decks = decks;
        this.keepAliveInterval = keepAliveInterval;
    }

    /** The DECK server serving the completion. */
    public ServerName serverName() {
        return placement.profileRef().serverRef().name();
    }

    /** The model profile serving the completion. */
    public ProfileId profileId() {
        return placement.profileRef().profile().id();
    }

    /**
     * Relays the completion to {@code out} until it ends, then ends the request on its lease. {@code errorEventOf}
     * writes a failure as the error event that's sent once the stream has started.
     */
    public void relayTo(final OutputStream out, final Function<RuntimeException, byte[]> errorEventOf) throws IOException {
        final BlockingQueue<DeckOutcome> deckOutcomes = new ArrayBlockingQueue<>(QUEUED_EVENTS);
        final var reader = Thread.ofVirtual().name("deck-reader-" + placement.leaseId()).start(() -> readDeck(deckOutcomes));
        long promptTokens = 0;
        long cachedTokens = 0;
        long completionTokens = 0;
        boolean started = false;
        boolean completionEnded = false;
        try {
            while (true) {
                final var deckOutcome = deckOutcomes.poll(keepAliveInterval.toMillis(), MILLISECONDS);
                if (deckOutcome == null) {
                    write(out, KEEP_ALIVE);
                    started = true;
                    continue;
                }
                switch (deckOutcome) {
                    case DeckEvent(final var event) -> {
                        if (event.usage() != null) {
                            promptTokens = event.usage().promptTokens();
                            cachedTokens = event.usage().cachedTokens();
                            completionTokens = event.usage().completionTokens();
                        }
                        if (event.kind() == Kind.USAGE_ONLY && !chatRequest.includeUsage()) {
                            continue;
                        }
                        write(out, event.text().getBytes(UTF_8));
                        started = true;
                        if (event.kind() == Kind.DONE || event.kind() == Kind.ERROR) {
                            completionEnded = true;
                        }
                    }
                    case DeckEnded() -> {
                        if (!completionEnded) {
                            fail(out, errorEventOf, started,
                                    new DeckStreamFailedException("DECK server " + serverName() + "'s stream ended before the completion did"));
                        }
                        return;
                    }
                    case DeckFailed(final var failure) -> {
                        fail(out, errorEventOf, started, failure);
                        return;
                    }
                }
            }
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        } finally {
            reader.interrupt();
            // TODO(#114): log the request's usage whether or not the client asked for it, for metrics and possibly routing decisions
            scheduler.endRequest(placement, promptTokens, cachedTokens, completionTokens);
        }
    }

    /** A failure before anything was written is thrown, so the client gets an error status; after that, it's an error event. */
    private static void fail(final OutputStream out, final Function<RuntimeException, byte[]> errorEventOf, final boolean started,
            final RuntimeException failure) throws IOException {
        if (!started) {
            throw failure;
        }
        write(out, errorEventOf.apply(failure));
    }

    private static void write(final OutputStream out, final byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    /** Waits for the lease, opens the completion on DECK and queues its events, then how the stream ended. */
    private void readDeck(final BlockingQueue<DeckOutcome> deckOutcomes) {
        DeckOutcome streamEnd = new DeckEnded();
        try {
            scheduler.awaitReady(placement);
            try (var deckEvents = decks.openChatStream(placement.profileRef().serverRef(), placement.leaseId(),
                    placement.profileRef().profile().modelName(), chatRequest)) {
                DeckChatEvent event;
                while ((event = deckEvents.nextEvent()) != null) {
                    deckOutcomes.put(new DeckEvent(event));
                }
            }
        } catch (InterruptedException exception) {
            // the relay has ended: nothing waits for the rest
            currentThread().interrupt();
            return;
        } catch (IOException exception) {
            streamEnd = new DeckFailed(new DeckStreamFailedException("DECK server " + serverName() + "'s stream broke off", exception));
        } catch (RuntimeException exception) {
            streamEnd = new DeckFailed(exception);
        }
        try {
            deckOutcomes.put(streamEnd);
        } catch (InterruptedException exception) {
            // the relay has ended
            currentThread().interrupt();
        }
    }

    /** What the reader learns from DECK: an event, the end of the stream, or a failure. */
    private sealed interface DeckOutcome {}

    private record DeckEvent(DeckChatEvent event) implements DeckOutcome {}

    private record DeckEnded() implements DeckOutcome {}

    private record DeckFailed(RuntimeException failure) implements DeckOutcome {}
}
