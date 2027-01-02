package com.strgmai.dealer.service;

import static com.strgmai.deck.client.model.DeckChatEvent.Kind.DONE;
import static com.strgmai.deck.client.model.DeckChatEvent.Kind.ERROR;
import static com.strgmai.deck.client.model.DeckChatEvent.Kind.USAGE_ONLY;
import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.strgmai.dealer.client.DeckRegistry;
import com.strgmai.dealer.exception.DeckStreamFailedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.dealer.model.RequestPlacement;
import com.strgmai.deck.client.DeckChatStream;
import com.strgmai.deck.client.model.DeckChatEvent;
import com.strgmai.util.IdleTimeoutException;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Relays a chat completion from DECK to the client. The request waits for its lease inside the stream (D431).
 * <ul>
 * <li>A reader thread places the request on a lease, which may wait in DEALER's queue. Then it waits for the lease to
 * be ready, opens the completion on the lease's DECK server, and reads DECK's events. The relay writes them to the
 * client as they arrive, and drops the usage-only chunk that the client didn't ask for. When the stream ends, the relay
 * ends the request on its lease with the usage that DECK reported.</li>
 * <li>While nothing comes for the keep-alive interval, the relay writes a comment line, which SSE clients ignore. For
 * example, the request waits in the queue, a model loads, or a long prompt is processed. Once the client has gone, a
 * write fails. The relay then ends, and stops the reader: a queued request is cancelled, and DECK's stream is closed.
 * </li>
 * <li>The response's headers name the request's placement if the reader reported it before the stream started. A
 * placement reported after that is named in a comment, before the answer.</li>
 * <li>If a failure happens before anything is written, the relay throws it, so the client gets an error status. Once
 * something is written, the status is already sent. The relay then writes an error event, and the stream ends without
 * {@code [DONE]} (#116).</li>
 * <li>DECK may end a lease, or lose it in a restart. If DECK no longer has the lease, the reader places the request one
 * more time, and opens the completion on the new lease (#118). By then, only comments have been written, so a comment
 * can still name the new lease's profile, before the answer (#553).</li>
 * </ul>
 */
public final class ChatRelay {
    /** The comment line written while DECK is silent: SSE clients ignore the lines that start with a colon. */
    private static final byte[] KEEP_ALIVE = ": keep-alive\n\n".getBytes(UTF_8);
    /** How many of DECK's events can wait for a slow client before the reader stops reading DECK. */
    private static final int QUEUED_EVENTS = 16;

    /** The session's id: the client's own, or the one that DEALER made for a request without one (D435). */
    private final SessionId sessionId;
    private final ChatRequest chatRequest;
    /**
     * The model that the client asked for, and the request's priority. A lost lease's request is placed again with
     * both.
     */
    private final ModelName modelName;
    private final Priority requestPriority;
    private final Scheduler scheduler;
    private final DeckRegistry decks;
    private final Duration keepAliveInterval;
    /** Places the request on a lease for its session. It may wait in DEALER's queue, until an interrupt cancels it. */
    private final Supplier<RequestPlacement> placeRequest;
    /**
     * Guards {@link #requestPlacement} and {@link #ended}: the reader places the request or moves it to a new lease, or
     * the relay ends the request, never both.
     */
    private final Object placementLock = new Object();
    /**
     * The lease that the request is on. It's null until the reader places the request. Then it's the first placement's
     * lease, or the lease that the request was placed on again after a loss.
     */
    private volatile @Nullable RequestPlacement requestPlacement;
    private boolean ended;

    ChatRelay(
            final SessionId sessionId,
            final Supplier<RequestPlacement> placeRequest,
            final ChatRequest chatRequest,
            final ModelName modelName,
            final Priority requestPriority,
            final Scheduler scheduler,
            final DeckRegistry decks,
            final Duration keepAliveInterval
    ) {
        this.sessionId = sessionId;
        this.placeRequest = placeRequest;
        this.chatRequest = chatRequest;
        this.modelName = modelName;
        this.requestPriority = requestPriority;
        this.scheduler = scheduler;
        this.decks = decks;
        this.keepAliveInterval = keepAliveInterval;
    }

    /** The session's id, which every answer to the request carries in {@code X-Session-Id} (D435). */
    public SessionId sessionId() {
        return sessionId;
    }

    /** The DECK server serving the completion. DECK's stream opens only once the request is placed. */
    private ServerName serverName() {
        return requireNonNull(requestPlacement, "DECK's stream opens on a placement")
                .profileRef()
                .serverRef()
                .name();
    }

    /**
     * Relays the completion to {@code out} until the completion ends, then ends the request on its lease.
     * <ul>
     * <li>{@code beforeFirstWrite} runs just before the stream's first bytes, if the request is placed by then. It gets
     * the profile that the request is on, so that the response's headers can name it.</li>
     * <li>If the request is placed, or placed again, after the stream started, {@code placementCommentOf} writes a
     * comment that names its profile, before its answer (#553, D431).</li>
     * <li>{@code errorEventOf} writes a failure as the error event that's sent once the stream has started.</li>
     * </ul>
     */
    public void relayTo(
            final OutputStream out,
            final Function<RuntimeException, byte[]> errorEventOf,
            final Function<ModelProfileRef, byte[]> placementCommentOf,
            final Consumer<ModelProfileRef> beforeFirstWrite
    ) throws IOException {
        final BlockingQueue<ReaderOutcome> readerOutcomes = new ArrayBlockingQueue<>(QUEUED_EVENTS);
        final var reader = Thread.ofVirtual()
                .name("deck-reader-" + modelName)
                .start(() -> readDeck(readerOutcomes));
        long promptTokens = 0;
        long cachedTokens = 0;
        long completionTokens = 0;
        boolean started = false;
        // the profile that the request is on, as the reader reports it: null until the first placement, then each new
        // one. The relay reads it from the queue, so the headers and the comments follow the order of the reports
        ModelProfileRef placedProfileRef = null;
        boolean completionEnded = false;
        try {
            while (true) {
                final var readerOutcome = readerOutcomes.poll(
                        keepAliveInterval.toMillis(),
                        MILLISECONDS
                );
                if (readerOutcome == null) {
                    if (!started && placedProfileRef != null) {
                        beforeFirstWrite.accept(placedProfileRef);
                    }
                    write(out, KEEP_ALIVE);
                    started = true;
                    continue;
                }
                switch (readerOutcome) {
                    case Placed(final var newRequestPlacement) -> {
                        placedProfileRef = newRequestPlacement.profileRef();
                        if (started) {
                            write(out, placementCommentOf.apply(placedProfileRef));
                        }
                    }
                    case DeckEvent(final var event) -> {
                        if (event.usage() != null) {
                            promptTokens = event.usage().promptTokens();
                            cachedTokens = event.usage().cachedTokens();
                            completionTokens = event.usage().completionTokens();
                        }
                        if (event.kind() == USAGE_ONLY && !chatRequest.includeUsage()) {
                            continue;
                        }
                        if (!started) {
                            beforeFirstWrite.accept(
                                    requireNonNull(
                                            placedProfileRef,
                                            "DECK's events follow a placement"
                                    )
                            );
                        }
                        write(out, event.text().getBytes(UTF_8));
                        started = true;
                        if (event.kind() == DONE || event.kind() == ERROR) {
                            completionEnded = true;
                        }
                    }
                    case DeckEnded() -> {
                        if (!completionEnded) {
                            fail(
                                    out,
                                    errorEventOf,
                                    started,
                                    new DeckStreamFailedException(
                                            "DECK server " + serverName()
                                                    + "'s stream ended before the completion did"
                                    )
                            );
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
            final @Nullable RequestPlacement endedRequestPlacement;
            synchronized (placementLock) {
                ended = true;
                endedRequestPlacement = requestPlacement;
            }
            // a request that was never placed has nothing to end: the interrupt cancels it in the queue
            if (endedRequestPlacement != null) {
                // TODO(#114): log the request's usage whether or not the client asked for it, for metrics and possibly
                // routing decisions
                scheduler.endRequest(
                        endedRequestPlacement,
                        promptTokens,
                        cachedTokens,
                        completionTokens
                );
            }
        }
    }

    /**
     * A failure before anything was written is thrown, so the client gets an error status. A later failure is written
     * as an error event.
     */
    private static void fail(
            final OutputStream out,
            final Function<RuntimeException, byte[]> errorEventOf,
            final boolean started,
            final RuntimeException failure
    ) throws IOException {
        if (!started) {
            throw failure;
        }
        write(out, errorEventOf.apply(failure));
    }

    private static void write(final OutputStream out, final byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    /**
     * Places the request, waits for the lease, opens the completion on DECK and queues its events. Each placement is
     * queued ahead of its lease's events. Then the reader queues how the stream ended.
     */
    private void readDeck(final BlockingQueue<ReaderOutcome> readerOutcomes) {
        ReaderOutcome streamEnd = new DeckEnded();
        try {
            final var firstRequestPlacement = placeRequest.get();
            if (!placeFirst(firstRequestPlacement)) {
                // the relay ended while the request waited: nothing waits for the completion
                return;
            }
            readerOutcomes.put(new Placed(firstRequestPlacement));
            final var openedEvents = openCompletion(firstRequestPlacement, readerOutcomes);
            if (openedEvents == null) {
                // the relay ended while the request was placed again: nothing waits for the completion
                return;
            }
            try (var deckEvents = openedEvents) {
                DeckChatEvent event;
                while ((event = deckEvents.nextEvent()) != null) {
                    readerOutcomes.put(new DeckEvent(event));
                }
            }
        } catch (InterruptedException exception) {
            // the relay has ended: nothing waits for the rest. Nothing reads the flag after this point either, because
            // the thread ends. The flag is restored so that code added later can't lose the interrupt
            currentThread().interrupt();
            return;
        } catch (IdleTimeoutException exception) {
            final var silentSeconds = exception.idleTimeout().toSeconds();
            streamEnd = new DeckFailed(
                    new DeckStreamFailedException(
                            "DECK server %s sent nothing for %s s"
                                    .formatted(serverName(), silentSeconds),
                            exception
                    )
            );
        } catch (IOException exception) {
            streamEnd = new DeckFailed(
                    new DeckStreamFailedException(
                            "DECK server " + serverName() + "'s stream broke off",
                            exception
                    )
            );
        } catch (RuntimeException exception) {
            streamEnd = new DeckFailed(exception);
        }
        try {
            readerOutcomes.put(streamEnd);
        } catch (InterruptedException exception) {
            // the relay has ended. Nothing reads the flag after this point, because the thread ends. The flag is
            // restored so that code added later can't lose the interrupt
            currentThread().interrupt();
        }
    }

    /**
     * Opens the completion on the request's lease. If DECK no longer has the lease, places the request one more time.
     * The new placement goes into {@code readerOutcomes}, ahead of the new lease's events, and the completion opens on
     * the new lease. A second loss throws {@link LeaseUnavailableException}, which tells the client to try again. Null
     * when the relay ended while the request was placed again.
     */
    private @Nullable DeckChatStream openCompletion(
            final RequestPlacement firstRequestPlacement,
            final BlockingQueue<ReaderOutcome> readerOutcomes
    ) throws InterruptedException {
        try {
            return openCompletionOn(firstRequestPlacement);
        } catch (LeaseLostException exception) {
            final var newRequestPlacement = scheduler.replaceLostLease(
                    firstRequestPlacement,
                    exception,
                    modelName,
                    requestPriority
            );
            if (!moveTo(newRequestPlacement)) {
                return null;
            }
            readerOutcomes.put(new Placed(newRequestPlacement));
            try {
                return openCompletionOn(newRequestPlacement);
            } catch (LeaseLostException again) {
                throw new LeaseUnavailableException(
                        "DECK server %s lost lease %s too: try again later"
                                .formatted(
                                        newRequestPlacement.profileRef().serverRef().name(),
                                        newRequestPlacement.leaseId()
                                ),
                        again
                );
            }
        }
    }

    private DeckChatStream openCompletionOn(final RequestPlacement targetRequestPlacement) {
        scheduler.awaitReady(targetRequestPlacement);
        return decks.openChatStream(
                targetRequestPlacement.profileRef().serverRef(),
                targetRequestPlacement.leaseId(),
                targetRequestPlacement.profileRef().profile().modelName(),
                chatRequest
        );
    }

    /**
     * Records the request's first placement. If the relay has ended meanwhile, because the client left while the
     * request waited, the request isn't placed: the new placement is ended instead. Whether the request was placed.
     * These are {@link #moveTo}'s steps, without a lost placement to end.
     */
    private boolean placeFirst(final RequestPlacement firstRequestPlacement) {
        synchronized (placementLock) {
            if (!ended) {
                requestPlacement = firstRequestPlacement;
                return true;
            }
        }
        scheduler.endRequest(firstRequestPlacement, 0, 0, 0);
        return false;
    }

    /**
     * Moves the request to {@code newRequestPlacement}, and ends the request on the lost lease. If the relay has ended
     * meanwhile, the request doesn't move: the new placement is ended instead, because the relay ended the lost one.
     * Whether the request moved.
     */
    private boolean moveTo(final RequestPlacement newRequestPlacement) {
        final @Nullable RequestPlacement lostRequestPlacement;
        synchronized (placementLock) {
            if (ended) {
                lostRequestPlacement = null;
            } else {
                lostRequestPlacement = requireNonNull(
                        requestPlacement,
                        "a lease is lost only once it was placed"
                );
                requestPlacement = newRequestPlacement;
            }
        }
        if (lostRequestPlacement == null) {
            scheduler.endRequest(newRequestPlacement, 0, 0, 0);
            return false;
        }
        scheduler.endRequest(lostRequestPlacement, 0, 0, 0);
        return true;
    }

    /**
     * What the reader tells the relay: a placement, one of DECK's events, the end of DECK's stream, or a failure.
     */
    private sealed interface ReaderOutcome {}

    private record Placed(RequestPlacement requestPlacement) implements ReaderOutcome {}

    private record DeckEvent(DeckChatEvent event) implements ReaderOutcome {}

    private record DeckEnded() implements ReaderOutcome {}

    private record DeckFailed(RuntimeException failure) implements ReaderOutcome {}
}
