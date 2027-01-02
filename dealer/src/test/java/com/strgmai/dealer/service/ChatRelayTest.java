package com.strgmai.dealer.service;

import static com.strgmai.dealer.model.SessionOrigin.CLIENT;
import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static com.strgmai.dealer.DealerFixtures.QWEN;
import static com.strgmai.dealer.DealerFixtures.SMALL_A;
import static com.strgmai.dealer.DealerFixtures.SMALL_B;
import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.strgmai.dealer.client.DeckRegistry;
import com.strgmai.dealer.exception.DeckErrorException;
import com.strgmai.dealer.exception.DeckStreamFailedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.dealer.model.RequestArrival;
import com.strgmai.dealer.model.RequestPlacement;
import com.strgmai.dealer.model.Session;
import com.strgmai.deck.client.DeckChatStreams;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import com.strgmai.util.IdleTimeoutException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

/**
 * How DEALER relays a completion. DEALER forwards DECK's events as they come, and writes keep-alive comments while
 * DECK is silent. A failure becomes an error status before anything is sent, and an error event after that (#116). The
 * relay also ends the request on its lease.
 */
// 3 s: ten times the slowest test, and under PIT's own timeout for a test (1.25 times its normal time plus 4 s).
// Suppose a mutant starves a relay: the relay's reader never delivers DECK's stream. The relay then writes keep-alives
// until this interrupt ends it, and the relay's test fails. So PIT doesn't mark the mutant as timed out, and doesn't
// start a new JVM for the next mutant
@Timeout(3)
@Tag("concurrency")
class ChatRelayTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration KEEP_ALIVE_INTERVAL = Duration.ofMillis(100);
    /**
     * A keep-alive interval that no test reaches, for a test that asserts the whole stream. A busy machine may delay
     * the reader, but it can't put a keep-alive into the stream (#554's review).
     */
    private static final Duration NO_KEEP_ALIVE = Duration.ofHours(1);
    private static final LeaseId LEASE_ID = new LeaseId("lease-1");
    private static final ModelName MODEL_NAME = new ModelName("small-a");
    private static final LeaseId NEW_LEASE_ID = new LeaseId("lease-2");
    /**
     * How long a test waits for what normally takes milliseconds: shorter than the class's timeout, so a failing wait
     * ends the test.
     */
    private static final long WAIT_MILLIS = 2000;
    private static final String KEEP_ALIVE = ": keep-alive\n\n";
    private static final String CHUNK = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"}}]}\n\n";
    private static final String USAGE = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n";
    private static final String DONE = "data: [DONE]\n\n";
    private static final String DECK_ERROR = "data: {\"error\":{\"message\":\"Provider nebius's stream broke off\",\"type\":\"upstream_error\"}}\n\n";
    private static final String ERROR_EVENT = "data: {\"error\":\"rendered\"}\n\n";

    private final Scheduler scheduler = mock(Scheduler.class);
    private final DeckRegistry decks = mock(DeckRegistry.class);
    private final RequestPlacement requestPlacement = new RequestPlacement(
            new Session(AGENT_A, new SessionId("s-1"), CLIENT),
            SMALL_A,
            LEASE_ID,
            new RequestArrival(0, Instant.EPOCH)
    );
    private final AtomicReference<RuntimeException> renderedFailure = new AtomicReference<>();
    /** The profile that the response's headers would name: the relay's profile, when its stream starts. */
    private final AtomicReference<ModelProfileId> startedOn = new AtomicReference<>();
    private final AtomicInteger starts = new AtomicInteger();
    /** How many bytes had been written when the hook ran: none, or the headers would come too late. */
    private final AtomicInteger writtenAtStart = new AtomicInteger(-1);

    private ChatRelay relay(final boolean includeUsage) {
        return relay(includeUsage, KEEP_ALIVE_INTERVAL);
    }

    private ChatRelay relay(final boolean includeUsage, final Duration keepAliveInterval) {
        return relay(() -> requestPlacement, includeUsage, keepAliveInterval);
    }

    /** A relay whose request {@code placeRequest} places: it may wait in the queue first. */
    private ChatRelay relayPlacedBy(final Supplier<RequestPlacement> placeRequest) {
        return relay(placeRequest, false, KEEP_ALIVE_INTERVAL);
    }

    private ChatRelay relay(
            final Supplier<RequestPlacement> placeRequest,
            final boolean includeUsage,
            final Duration keepAliveInterval
    ) {
        return new ChatRelay(
                new SessionId("s-1"),
                placeRequest,
                ChatRequest.parse(
                        "{\"stream\": true, \"stream_options\": {\"include_usage\": " + includeUsage + "}, \"messages\": []}",
                        JSON
                ),
                MODEL_NAME,
                Priority.DEFAULT_REQUEST,
                scheduler,
                decks,
                keepAliveInterval
        );
    }

    private byte[] errorEventOf(final RuntimeException failure) {
        renderedFailure.set(failure);
        return ERROR_EVENT.getBytes(UTF_8);
    }

    private String relayTo(final ChatRelay chatRelay) throws IOException {
        return relayTo(chatRelay, new ByteArrayOutputStream());
    }

    /** Relays into {@code out}, which a test's DECK may watch: its methods are synchronized. */
    private String relayTo(
            final ChatRelay chatRelay,
            final ByteArrayOutputStream out
    ) throws IOException {
        chatRelay.relayTo(
                out,
                this::errorEventOf,
                ChatRelayTest::placementComment,
                profileRef -> {
                    startedOn.set(profileRef.profile().id());
                    starts.incrementAndGet();
                    writtenAtStart.set(out.size());
                }
        );
        return out.toString(UTF_8);
    }

    /** Relays into {@code out} with the test's encoders. The test doesn't watch the stream's start. */
    private void relayUnwatched(
            final ChatRelay chatRelay,
            final OutputStream out
    ) throws IOException {
        chatRelay.relayTo(
                out,
                this::errorEventOf,
                ChatRelayTest::placementComment,
                profileRef -> {}
        );
    }

    /** A placement that waits in the queue until an interrupt cancels it, as the scheduler's placement does. */
    private static Supplier<RequestPlacement> queuedUntilInterrupted(
            final AtomicBoolean cancelled
    ) {
        return () -> {
            try {
                return new CompletableFuture<RequestPlacement>().get();
            } catch (InterruptedException exception) {
                cancelled.set(true);
                currentThread().interrupt();
                throw new LeaseUnavailableException("Interrupted while queued", exception);
            } catch (ExecutionException exception) {
                throw new IllegalStateException(exception);
            }
        };
    }

    /** A placement comment as the test renders it: the controller renders the real one. */
    private static byte[] placementComment(final ModelProfileRef profileRef) {
        return placed(profileRef).getBytes(UTF_8);
    }

    private static String placed(final ModelProfileRef profileRef) {
        return ": placed on " + profileRef.key() + "\n\n";
    }

    private void deckSends(final String events) {
        when(
                decks.openChatStream(
                        eq(SMALL_A.serverRef()),
                        eq(LEASE_ID),
                        eq(SMALL_A.profile().modelName()),
                        any()
                )
        )
                .thenReturn(DeckChatStreams.of(events));
    }

    @Test
    void decksEventsAreRelayedWithoutTheUsageChunkTheClientDidntAskFor() throws IOException {
        deckSends(CHUNK + USAGE + DONE);
        assertThat(relayTo(relay(false, NO_KEEP_ALIVE))).isEqualTo(CHUNK + DONE);
        verify(scheduler).awaitReady(requestPlacement);
        verify(scheduler).endRequest(requestPlacement, 12, 4, 3);
    }

    @Test
    void aClientThatAsksForUsageGetsTheUsageChunk() throws IOException {
        deckSends(CHUNK + USAGE + DONE);
        assertThat(relayTo(relay(true, NO_KEEP_ALIVE))).isEqualTo(CHUNK + USAGE + DONE);
    }

    /**
     * While DECK sends nothing, DEALER writes a comment every interval; the first one sends the 200. DECK answers only
     * once two comments were written, so a busy machine can't make the test fail (#539).
     */
    @Test
    void aSilentDeckGetsKeepAliveComments() throws IOException {
        final var out = new ByteArrayOutputStream();
        when(decks.openChatStream(any(), any(), any(), any())).thenAnswer(invocation -> {
            await().until(() -> out.toString(UTF_8).startsWith(KEEP_ALIVE + KEEP_ALIVE));
            return DeckChatStreams.of(CHUNK + DONE);
        });
        final var relayed = relayTo(relay(false), out);
        assertThat(relayed).startsWith(KEEP_ALIVE + KEEP_ALIVE).endsWith(CHUNK + DONE);
        // the first keep-alive starts the stream. The headers are set just before the first keep-alive, and only then
        assertThat(starts).hasValue(1);
        assertThat(writtenAtStart).hasValue(0);
        assertThat(startedOn.get()).isEqualTo(SMALL_A.profile().id());
    }

    /** Each write reaches the client at once: the relay flushes after every event, as streaming needs (#115). */
    @Test
    void eachEventIsFlushedAsItsWritten() throws IOException {
        deckSends(CHUNK + DONE);
        final var flushedAt = new ArrayList<Integer>();
        final var out = new ByteArrayOutputStream() {
            @Override
            public void flush() {
                flushedAt.add(size());
            }
        };
        relayUnwatched(relay(false, NO_KEEP_ALIVE), out);
        assertThat(flushedAt).containsExactly(CHUNK.length(), CHUNK.length() + DONE.length());
    }

    /** A relay whose thread is interrupted stops, keeps the interrupt, and ends the request on its lease. */
    @Test
    void anInterruptedRelayEndsTheRequestAndKeepsTheInterrupt() throws Exception {
        final var silentDeck = new PipedInputStream(new PipedOutputStream());
        when(decks.openChatStream(any(), any(), any(), any()))
                .thenReturn(DeckChatStreams.of(silentDeck));
        final var stillInterrupted = new AtomicBoolean();
        final var relaying = Thread.ofVirtual().start(() -> {
            try {
                relayUnwatched(relay(false), new ByteArrayOutputStream());
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
            stillInterrupted.set(currentThread().isInterrupted());
        });
        verify(decks, timeout(WAIT_MILLIS)).openChatStream(any(), any(), any(), any());
        relaying.interrupt();
        assertThat(relaying.join(Duration.ofMillis(WAIT_MILLIS))).isTrue();
        assertThat(stillInterrupted).isTrue();
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
    }

    /** Before anything is written, a failure is thrown, so the client gets an error status; the request still ends. */
    @Test
    void aFailureBeforeAnythingIsWrittenIsThrown() {
        final var deckError = new DeckErrorException(
                429,
                "{\"error\":{\"message\":\"Rate limit reached\",\"type\":\"rate_limit\"}}"
        );
        when(decks.openChatStream(any(), any(), any(), any())).thenThrow(deckError);
        assertThatThrownBy(() -> relayTo(relay(false, NO_KEEP_ALIVE))).isSameAs(deckError);
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
        assertThat(renderedFailure.get()).isNull();
    }

    @Test
    void aLeaseThatNeverBecomesReadyIsThrown() {
        final var unavailable = new LeaseUnavailableException("Lease lease-1 never became ready");
        doThrow(unavailable).when(scheduler).awaitReady(requestPlacement);
        assertThatThrownBy(() -> relayTo(relay(false, NO_KEEP_ALIVE))).isSameAs(unavailable);
    }

    /**
     * After a keep-alive, the status is sent: the failure becomes an error event. DECK fails only once a comment was
     * written, so a busy machine can't make the test fail (#539).
     */
    @Test
    void aFailureAfterAKeepAliveIsAnErrorEvent() throws IOException {
        final var deckError = new DeckErrorException(
                503,
                "{\"error\":{\"message\":\"Provider nebius error 500\",\"type\":\"upstream_error\"}}"
        );
        final var out = new ByteArrayOutputStream();
        when(decks.openChatStream(any(), any(), any(), any())).thenAnswer(invocation -> {
            await().until(() -> out.toString(UTF_8).startsWith(KEEP_ALIVE));
            throw deckError;
        });
        assertThat(relayTo(relay(false), out)).startsWith(KEEP_ALIVE).endsWith(ERROR_EVENT);
        assertThat(renderedFailure.get()).isSameAs(deckError);
    }

    @Test
    void aDeckStreamThatBreaksOffAfterAnEventEndsWithAnErrorEvent() throws IOException {
        when(decks.openChatStream(any(), any(), any(), any()))
                .thenReturn(DeckChatStreams.breakingAfter(CHUNK));
        assertThat(relayTo(relay(false, NO_KEEP_ALIVE))).isEqualTo(CHUNK + ERROR_EVENT);
        assertThat(renderedFailure.get())
                .isInstanceOf(DeckStreamFailedException.class)
                .hasMessage("DECK server stub's stream broke off")
                .hasCauseInstanceOf(IOException.class);
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
    }

    /** #426: when DECK's answer goes silent, the error event says so, rather than saying that the stream failed. */
    @Test
    void aDeckStreamThatGoesSilentEndsWithAnErrorEventThatSaysSo() throws IOException {
        when(decks.openChatStream(any(), any(), any(), any()))
                .thenReturn(DeckChatStreams.goingSilentAfter(CHUNK, Duration.ofSeconds(360)));
        assertThat(relayTo(relay(false, NO_KEEP_ALIVE))).isEqualTo(CHUNK + ERROR_EVENT);
        assertThat(renderedFailure.get())
                .isInstanceOf(DeckStreamFailedException.class)
                .hasMessage("DECK server stub sent nothing for 360 s")
                .hasCauseInstanceOf(IdleTimeoutException.class);
    }

    @Test
    void aDeckStreamThatEndsBeforeTheCompletionDidEndsWithAnErrorEvent() throws IOException {
        deckSends(CHUNK);
        assertThat(relayTo(relay(false, NO_KEEP_ALIVE))).isEqualTo(CHUNK + ERROR_EVENT);
        assertThat(renderedFailure.get())
                .isInstanceOf(DeckStreamFailedException.class)
                .hasMessage("DECK server stub's stream ended before the completion did");
    }

    /** A DECK stream that ends with no event at all, before anything was written, is a 502 for the client. */
    @Test
    void anEmptyDeckStreamIsThrown() {
        deckSends("");
        assertThatThrownBy(() -> relayTo(relay(false, NO_KEEP_ALIVE)))
                .isInstanceOf(DeckStreamFailedException.class)
                .hasMessage("DECK server stub's stream ended before the completion did");
    }

    @Test
    void decksOwnErrorEventIsRelayedAndEndsTheStream() throws IOException {
        deckSends(CHUNK + DECK_ERROR);
        assertThat(relayTo(relay(false, NO_KEEP_ALIVE))).isEqualTo(CHUNK + DECK_ERROR);
        assertThat(renderedFailure.get()).isNull();
    }

    /** A client that has gone fails the next write: the request ends, and the reader closes DECK's stream. */
    private LeaseLostException lost(final LeaseId leaseId) {
        return new LeaseLostException(
                new ServerName("stub"),
                leaseId,
                new IllegalStateException("DECK error 409")
        );
    }

    /**
     * DECK no longer has the lease (#118). The request is placed again, and the completion is relayed from the new
     * lease. The headers name the new lease. The request ends on both leases: on the lost lease without usage, and on
     * the new lease with usage.
     */
    @Test
    void aLostLeasesRequestIsPlacedAgainAndRelayedFromTheNewLease() throws IOException {
        final var newRequestPlacement = new RequestPlacement(
                requestPlacement.session(),
                SMALL_B,
                NEW_LEASE_ID,
                requestPlacement.arrival()
        );
        when(decks.openChatStream(eq(SMALL_A.serverRef()), eq(LEASE_ID), any(), any()))
                .thenThrow(lost(LEASE_ID));
        when(
                scheduler.replaceLostLease(
                        eq(requestPlacement),
                        any(),
                        eq(MODEL_NAME),
                        eq(Priority.DEFAULT_REQUEST)
                )
        )
                .thenReturn(newRequestPlacement);
        when(
                decks.openChatStream(
                        eq(SMALL_B.serverRef()),
                        eq(NEW_LEASE_ID),
                        eq(SMALL_B.profile().modelName()),
                        any()
                )
        )
                .thenReturn(DeckChatStreams.of(CHUNK + USAGE + DONE));
        assertThat(relayTo(relay(false, NO_KEEP_ALIVE))).isEqualTo(CHUNK + DONE);
        assertThat(startedOn.get()).isEqualTo(SMALL_B.profile().id());
        verify(scheduler).awaitReady(newRequestPlacement);
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
        verify(scheduler).endRequest(newRequestPlacement, 12, 4, 3);
    }

    /** A loss found while waiting for the lease to be ready is handled the same way: the request is placed again. */
    @Test
    void aLeaseLostWhileWaitingForItToBeReadyIsPlacedAgainToo() throws IOException {
        final var newRequestPlacement = new RequestPlacement(
                requestPlacement.session(),
                SMALL_B,
                NEW_LEASE_ID,
                requestPlacement.arrival()
        );
        doThrow(lost(LEASE_ID)).when(scheduler).awaitReady(requestPlacement);
        when(
                scheduler.replaceLostLease(
                        eq(requestPlacement),
                        any(),
                        eq(MODEL_NAME),
                        eq(Priority.DEFAULT_REQUEST)
                )
        )
                .thenReturn(newRequestPlacement);
        when(decks.openChatStream(eq(SMALL_B.serverRef()), eq(NEW_LEASE_ID), any(), any()))
                .thenReturn(DeckChatStreams.of(CHUNK + DONE));
        assertThat(relayTo(relay(false, NO_KEEP_ALIVE))).isEqualTo(CHUNK + DONE);
        verify(decks, never()).openChatStream(any(), eq(LEASE_ID), any(), any());
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
    }

    /**
     * The request still waits in the queue when the first keep-alive goes out (D431). The stream starts without
     * placement headers. Once the request is placed, a comment names its profile before the answer.
     */
    @Test
    void aRequestStillQueuedWhenTheStreamStartsIsNamedInAComment() throws IOException {
        final var out = new ByteArrayOutputStream();
        deckSends(CHUNK + DONE);
        final var queued = relayPlacedBy(() -> {
            await().until(() -> out.toString(UTF_8).startsWith(KEEP_ALIVE));
            return requestPlacement;
        });
        final var relayed = relayTo(queued, out);
        assertThat(relayed).startsWith(KEEP_ALIVE);
        assertThat(relayed.replace(KEEP_ALIVE, "")).isEqualTo(placed(SMALL_A) + CHUNK + DONE);
        assertThat(starts).hasValue(0);
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
    }

    /**
     * A client that leaves while its request waits in the queue (#463). The keep-alive fails, and the relay interrupts
     * the reader, which cancels the queued request. Nothing is placed, so nothing is ended.
     */
    @Test
    void aClientThatLeavesWhileQueuedCancelsItsRequest() {
        final var cancelled = new AtomicBoolean();
        final OutputStream goneClient = new OutputStream() {
            @Override
            public void write(final int oneByte) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        final var queued = relayPlacedBy(queuedUntilInterrupted(cancelled));
        assertThatThrownBy(() -> relayUnwatched(queued, goneClient))
                .isInstanceOf(IOException.class);
        await().atMost(Duration.ofMillis(WAIT_MILLIS)).untilTrue(cancelled);
        verify(scheduler, never()).endRequest(any(), anyLong(), anyLong(), anyLong());
        verify(decks, never()).openChatStream(any(), any(), any(), any());
    }

    /**
     * The request is placed just as its client leaves. The placement arrives after the relay has ended, so the reader
     * ends it at once, and opens no completion. The client's write fails only once the placement is under way.
     */
    @Test
    void aPlacementThatArrivesAfterTheClientLeftIsEnded() {
        final var placing = new CompletableFuture<Void>();
        final var placed = new CompletableFuture<Void>();
        final OutputStream goneClient = new OutputStream() {
            @Override
            public void write(final int oneByte) throws IOException {
                placing.join();
                throw new IOException("Broken pipe");
            }
        };
        // join() ignores the reader's interrupt, because a placement that DECK has already granted would arrive anyway
        final var placedLate = relayPlacedBy(() -> {
            placing.complete(null);
            placed.join();
            return requestPlacement;
        });
        assertThatThrownBy(() -> relayUnwatched(placedLate, goneClient))
                .isInstanceOf(IOException.class);
        verify(scheduler, never()).endRequest(any(), anyLong(), anyLong(), anyLong());
        placed.complete(null);
        verify(scheduler, timeout(WAIT_MILLIS)).endRequest(requestPlacement, 0, 0, 0);
        verify(scheduler, never()).awaitReady(any());
        verify(decks, never()).openChatStream(any(), any(), any(), any());
    }

    /**
     * DECK loses the lease after the stream has started (#553). The first keep-alive went out with headers that name
     * the lost lease's profile, on a local server. The request is placed again on an external server. So a comment
     * names that profile before its answer, and the user can see that the answer came from outside (EM22).
     */
    @Test
    void aMoveToAnotherServerAfterTheHeadersIsNamedInAComment() throws IOException {
        final var out = new ByteArrayOutputStream();
        losesTheLeaseAfterTheFirstKeepAlive(out, QWEN);
        final var relayed = relayTo(relay(false), out);
        assertThat(relayed).startsWith(KEEP_ALIVE);
        assertThat(relayed.replace(KEEP_ALIVE, "")).isEqualTo(placed(QWEN) + CHUNK + DONE);
        assertThat(startedOn.get()).isEqualTo(SMALL_A.profile().id());
    }

    /** A request placed again on the profile that the headers named is named too: each move gets a comment (D431). */
    @Test
    void aMoveToTheSameProfileAfterTheHeadersIsNamedToo() throws IOException {
        final var out = new ByteArrayOutputStream();
        losesTheLeaseAfterTheFirstKeepAlive(out, SMALL_A);
        final var relayed = relayTo(relay(false), out);
        assertThat(relayed).startsWith(KEEP_ALIVE);
        assertThat(relayed.replace(KEEP_ALIVE, "")).isEqualTo(placed(SMALL_A) + CHUNK + DONE);
    }

    /**
     * DECK loses the first lease once the first keep-alive has reached {@code out}, so the headers have named that
     * lease's profile. The request is then placed again on {@code newProfileRef}, whose DECK sends a short completion.
     */
    private void losesTheLeaseAfterTheFirstKeepAlive(
            final ByteArrayOutputStream out,
            final ModelProfileRef newProfileRef
    ) {
        final var newRequestPlacement = new RequestPlacement(
                requestPlacement.session(),
                newProfileRef,
                NEW_LEASE_ID,
                requestPlacement.arrival()
        );
        doAnswer(invocation -> {
            await().until(() -> out.toString(UTF_8).startsWith(KEEP_ALIVE));
            throw lost(LEASE_ID);
        })
                .when(scheduler)
                .awaitReady(requestPlacement);
        when(
                scheduler.replaceLostLease(
                        eq(requestPlacement),
                        any(),
                        eq(MODEL_NAME),
                        eq(Priority.DEFAULT_REQUEST)
                )
        )
                .thenReturn(newRequestPlacement);
        when(decks.openChatStream(eq(newProfileRef.serverRef()), eq(NEW_LEASE_ID), any(), any()))
                .thenReturn(DeckChatStreams.of(CHUNK + DONE));
    }

    /**
     * When the lease is lost again on the new placement, the client is told to try later, with nothing written. The
     * request ends on both leases.
     */
    @Test
    void aLeaseLostAgainTellsTheClientToTryLater() {
        final var newRequestPlacement = new RequestPlacement(
                requestPlacement.session(),
                SMALL_B,
                NEW_LEASE_ID,
                requestPlacement.arrival()
        );
        when(decks.openChatStream(eq(SMALL_A.serverRef()), eq(LEASE_ID), any(), any()))
                .thenThrow(lost(LEASE_ID));
        when(
                scheduler.replaceLostLease(
                        eq(requestPlacement),
                        any(),
                        eq(MODEL_NAME),
                        eq(Priority.DEFAULT_REQUEST)
                )
        )
                .thenReturn(newRequestPlacement);
        when(decks.openChatStream(eq(SMALL_B.serverRef()), eq(NEW_LEASE_ID), any(), any()))
                .thenThrow(lost(NEW_LEASE_ID));
        assertThatThrownBy(() -> relayTo(relay(false, NO_KEEP_ALIVE)))
                .isInstanceOf(LeaseUnavailableException.class)
                .hasMessage("DECK server stub lost lease lease-2 too: try again later")
                .hasCauseInstanceOf(LeaseLostException.class);
        assertThat(startedOn.get()).isNull();
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
        verify(scheduler).endRequest(newRequestPlacement, 0, 0, 0);
    }

    /**
     * A client that leaves while its request is placed again. The relay ends the request on the lost lease. Once the
     * new placement arrives, the reader ends it without opening the completion. Nothing stays counted in flight. The
     * client's keep-alive fails only once the reader is placing the request again, so a delayed reader can't end the
     * test before that (#555).
     */
    @Test
    void aClientThatLeavesWhileItsRequestIsPlacedAgainLeavesNothingInFlight() {
        final var newRequestPlacement = new RequestPlacement(
                requestPlacement.session(),
                SMALL_B,
                NEW_LEASE_ID,
                requestPlacement.arrival()
        );
        final var placingAgain = new CompletableFuture<Void>();
        final var placedAgain = new CompletableFuture<Void>();
        when(decks.openChatStream(eq(SMALL_A.serverRef()), eq(LEASE_ID), any(), any()))
                .thenThrow(lost(LEASE_ID));
        // join() ignores the reader's interrupt, because a placement that DECK has already granted would arrive anyway
        when(
                scheduler.replaceLostLease(
                        eq(requestPlacement),
                        any(),
                        eq(MODEL_NAME),
                        eq(Priority.DEFAULT_REQUEST)
                )
        )
                .thenAnswer(invocation -> {
                    placingAgain.complete(null);
                    placedAgain.join();
                    return newRequestPlacement;
                });
        final OutputStream goneClient = new OutputStream() {
            @Override
            public void write(final int oneByte) throws IOException {
                placingAgain.join();
                throw new IOException("Broken pipe");
            }
        };
        assertThatThrownBy(() -> relayUnwatched(relay(false), goneClient))
                .isInstanceOf(IOException.class);
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
        placedAgain.complete(null);
        verify(scheduler, timeout(WAIT_MILLIS)).endRequest(newRequestPlacement, 0, 0, 0);
        verify(scheduler, never()).awaitReady(newRequestPlacement);
        verify(decks, never()).openChatStream(any(), eq(NEW_LEASE_ID), any(), any());
    }

    @Test
    void aClientThatHasGoneEndsTheRequestAndClosesDecksStream() throws Exception {
        final var deckEvents = new PipedOutputStream();
        final var closed = new AtomicBoolean();
        final var deckStream = new PipedInputStream(deckEvents) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
        when(decks.openChatStream(any(), any(), any(), any()))
                .thenReturn(DeckChatStreams.of(deckStream));
        deckEvents.write(CHUNK.getBytes(UTF_8));
        deckEvents.flush();
        final OutputStream goneClient = new OutputStream() {
            @Override
            public void write(final int oneByte) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        assertThatThrownBy(() -> relayUnwatched(relay(false, NO_KEEP_ALIVE), goneClient))
                .isInstanceOf(IOException.class)
                .hasMessage("Broken pipe");
        verify(scheduler).endRequest(requestPlacement, 0, 0, 0);
        await().atMost(Duration.ofMillis(WAIT_MILLIS)).untilTrue(closed);
    }
}
