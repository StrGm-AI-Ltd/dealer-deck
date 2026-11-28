package ai.strgm.dealer.service;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static ai.strgm.dealer.DealerFixtures.SMALL_A;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.strgm.dealer.client.DeckRegistry;
import ai.strgm.dealer.exception.DeckErrorException;
import ai.strgm.dealer.exception.DeckStreamFailedException;
import ai.strgm.dealer.exception.LeaseUnavailableException;
import ai.strgm.dealer.model.RequestPlacement;
import ai.strgm.dealer.model.Session;
import ai.strgm.deck.client.DeckChatStreams;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.LeaseId;
import ai.strgm.types.ProfileId;
import ai.strgm.types.ServerName;
import ai.strgm.types.SessionId;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

/**
 * How DEALER relays a completion: DECK's events as they come, keep-alive comments while DECK is silent, a failure as
 * an error status before anything is sent and as an error event after (#116), and the request's end on its lease.
 */
@Timeout(30)
class ChatRelayTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration KEEP_ALIVE_INTERVAL = Duration.ofMillis(100);
    private static final LeaseId LEASE_ID = new LeaseId("lease-1");
    private static final String KEEP_ALIVE = ": keep-alive\n\n";
    private static final String CHUNK = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"}}]}\n\n";
    private static final String USAGE = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n";
    private static final String DONE = "data: [DONE]\n\n";
    private static final String DECK_ERROR = "data: {\"error\":{\"message\":\"Provider nebius's stream broke off\",\"type\":\"upstream_error\"}}\n\n";
    private static final String ERROR_EVENT = "data: {\"error\":\"rendered\"}\n\n";

    private final Scheduler scheduler = mock(Scheduler.class);
    private final DeckRegistry decks = mock(DeckRegistry.class);
    private final RequestPlacement placement = new RequestPlacement(new Session(AGENT_A, new SessionId("s-1")), SMALL_A, LEASE_ID);
    private final AtomicReference<RuntimeException> renderedFailure = new AtomicReference<>();

    private ChatRelay relay(final boolean includeUsage) {
        return new ChatRelay(placement, ChatRequest.parse("{\"stream\": true, \"stream_options\": {\"include_usage\": " + includeUsage + "}, \"messages\": []}", JSON),
                scheduler, decks, KEEP_ALIVE_INTERVAL);
    }

    private byte[] errorEventOf(final RuntimeException failure) {
        renderedFailure.set(failure);
        return ERROR_EVENT.getBytes(UTF_8);
    }

    private String relayTo(final ChatRelay chatRelay) throws IOException {
        final var out = new ByteArrayOutputStream();
        chatRelay.relayTo(out, this::errorEventOf);
        return out.toString(UTF_8);
    }

    private void deckSends(final String events) {
        when(decks.openChatStream(eq(SMALL_A.serverRef()), eq(LEASE_ID), eq(SMALL_A.profile().modelName()), any())).thenReturn(DeckChatStreams.of(events));
    }

    @Test
    void theRelayNamesTheServerAndProfileItRunsOn() {
        assertThat(relay(false).serverName()).isEqualTo(new ServerName("stub"));
        assertThat(relay(false).profileId()).isEqualTo(new ProfileId("small-a"));
    }

    @Test
    void decksEventsAreRelayedWithoutTheUsageChunkTheClientDidntAskFor() throws IOException {
        deckSends(CHUNK + USAGE + DONE);
        assertThat(relayTo(relay(false))).isEqualTo(CHUNK + DONE);
        verify(scheduler).awaitReady(placement);
        verify(scheduler).endRequest(placement, 12, 4, 3);
    }

    @Test
    void aClientThatAsksForUsageGetsTheUsageChunk() throws IOException {
        deckSends(CHUNK + USAGE + DONE);
        assertThat(relayTo(relay(true))).isEqualTo(CHUNK + USAGE + DONE);
    }

    /** While DECK sends nothing, DEALER writes a comment every interval; the first one sends the 200. */
    @Test
    void aSilentDeckGetsKeepAliveComments() throws IOException {
        when(decks.openChatStream(any(), any(), any(), any())).thenAnswer(invocation -> {
            Thread.sleep(KEEP_ALIVE_INTERVAL.multipliedBy(3).toMillis());
            return DeckChatStreams.of(CHUNK + DONE);
        });
        final var relayed = relayTo(relay(false));
        assertThat(relayed).startsWith(KEEP_ALIVE + KEEP_ALIVE).endsWith(CHUNK + DONE);
    }

    /** Before anything is written, a failure is thrown, so the client gets an error status; the request still ends. */
    @Test
    void aFailureBeforeAnythingIsWrittenIsThrown() {
        final var deckError = new DeckErrorException(429, "{\"error\":{\"message\":\"Rate limit reached\",\"type\":\"rate_limit\"}}");
        when(decks.openChatStream(any(), any(), any(), any())).thenThrow(deckError);
        assertThatThrownBy(() -> relayTo(relay(false))).isSameAs(deckError);
        verify(scheduler).endRequest(placement, 0, 0, 0);
        assertThat(renderedFailure.get()).isNull();
    }

    @Test
    void aLeaseThatNeverBecomesReadyIsThrown() {
        final var unavailable = new LeaseUnavailableException("Lease lease-1 never became ready");
        doThrow(unavailable).when(scheduler).awaitReady(placement);
        assertThatThrownBy(() -> relayTo(relay(false))).isSameAs(unavailable);
    }

    /** After a keep-alive, the status is sent: the failure becomes an error event. */
    @Test
    void aFailureAfterAKeepAliveIsAnErrorEvent() throws IOException {
        final var deckError = new DeckErrorException(503, "{\"error\":{\"message\":\"Provider nebius error 500\",\"type\":\"upstream_error\"}}");
        when(decks.openChatStream(any(), any(), any(), any())).thenAnswer(invocation -> {
            Thread.sleep(KEEP_ALIVE_INTERVAL.multipliedBy(2).toMillis());
            throw deckError;
        });
        assertThat(relayTo(relay(false))).startsWith(KEEP_ALIVE).endsWith(ERROR_EVENT);
        assertThat(renderedFailure.get()).isSameAs(deckError);
    }

    @Test
    void aDeckStreamThatBreaksOffAfterAnEventEndsWithAnErrorEvent() throws IOException {
        when(decks.openChatStream(any(), any(), any(), any())).thenReturn(DeckChatStreams.breakingAfter(CHUNK));
        assertThat(relayTo(relay(false))).isEqualTo(CHUNK + ERROR_EVENT);
        assertThat(renderedFailure.get()).isInstanceOf(DeckStreamFailedException.class).hasMessage("DECK server stub's stream broke off")
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void aDeckStreamThatEndsBeforeTheCompletionDidEndsWithAnErrorEvent() throws IOException {
        deckSends(CHUNK);
        assertThat(relayTo(relay(false))).isEqualTo(CHUNK + ERROR_EVENT);
        assertThat(renderedFailure.get()).isInstanceOf(DeckStreamFailedException.class).hasMessage("DECK server stub's stream ended before the completion did");
    }

    /** A DECK stream that ends with no event at all, before anything was written, is a 502 for the client. */
    @Test
    void anEmptyDeckStreamIsThrown() {
        deckSends("");
        assertThatThrownBy(() -> relayTo(relay(false))).isInstanceOf(DeckStreamFailedException.class)
                .hasMessage("DECK server stub's stream ended before the completion did");
    }

    @Test
    void decksOwnErrorEventIsRelayedAndEndsTheStream() throws IOException {
        deckSends(CHUNK + DECK_ERROR);
        assertThat(relayTo(relay(false))).isEqualTo(CHUNK + DECK_ERROR);
        assertThat(renderedFailure.get()).isNull();
    }

    /** A client that has gone fails the next write: the request ends, and the reader closes DECK's stream. */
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
        when(decks.openChatStream(any(), any(), any(), any())).thenReturn(DeckChatStreams.of(deckStream));
        deckEvents.write(CHUNK.getBytes(UTF_8));
        deckEvents.flush();
        final OutputStream goneClient = new OutputStream() {
            @Override
            public void write(final int oneByte) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        assertThatThrownBy(() -> relay(false).relayTo(goneClient, this::errorEventOf)).isInstanceOf(IOException.class).hasMessage("Broken pipe");
        verify(scheduler).endRequest(placement, 0, 0, 0);
        await().atMost(Duration.ofSeconds(5)).untilTrue(closed);
    }
}
