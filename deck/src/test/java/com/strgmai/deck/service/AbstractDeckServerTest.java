package com.strgmai.deck.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.CHUNK;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.DONE;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.ERROR;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.mapper.DeckApiMapper;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.model.UpstreamChatEvent;
import com.strgmai.deck.model.UpstreamChatEvent.Usage;
import com.strgmai.deck.util.TokenEstimates;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/** The lease store both DECK servers share, through a server that grants every lease, loading. */
@ExtendWith(OutputCaptureExtension.class)
class AbstractDeckServerTest {
    private static final ModelProfileId SMALL = new ModelProfileId("small-a");
    private static final ModelProfileId LARGE = new ModelProfileId("large");
    private static final SessionRef SESSION = new SessionRef("agent-a/s-1");
    private static final SessionRef OTHER_SESSION = new SessionRef("agent-b/s-1");
    private static final int RECENT_LEASES = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SERVER_LABEL = "Provider test";
    private static final ChatRequest CHAT_REQUEST = ChatRequest.parse(
            "{\"messages\": [{\"role\": \"user\", \"content\": \"" + "x".repeat(40) + "\"}]}",
            JSON
    );
    private static final UpstreamChatEvent HELLO = new UpstreamChatEvent(
            "data: hello\n\n",
            CHUNK,
            null,
            5
    );
    private static final UpstreamChatEvent USAGE = new UpstreamChatEvent(
            "data: usage\n\n",
            CHUNK,
            new Usage(100, 20, 50),
            0
    );
    private static final UpstreamChatEvent FINISHED = new UpstreamChatEvent(
            "data: done\n\n",
            DONE,
            null,
            0
    );
    private static final UpstreamChatEvent FAILED = new UpstreamChatEvent(
            "data: failed\n\n",
            ERROR,
            null,
            0
    );
    private static final Map<ModelProfileId, ModelProfile> PROFILES = Map.of(
            SMALL,
            profile(SMALL, new TokenPrices(1.0, 0, 0)),
            LARGE,
            profile(LARGE, new TokenPrices(3.0, 0, 0))
    );

    private final GrantingServer server = new GrantingServer();

    @Test
    void aSessionThatAsksAgainForTheSameProfileGetsTheLeaseItHolds() {
        final var first = server.acquireLease(SMALL, SESSION);
        final var again = server.acquireLease(SMALL, SESSION);
        assertThat(first.created()).isTrue();
        assertThat(again.created()).isFalse();
        assertThat(again.lease().id()).isEqualTo(first.lease().id());
        assertThat(server.acquireLease(LARGE, SESSION).created()).isTrue();
        assertThat(server.acquireLease(SMALL, OTHER_SESSION).created()).isTrue();
    }

    /** Reading a profile may wait for the database, so it happens before the lock that every lease operation needs. */
    @Test
    void theProfileIsReadBeforeTheLockIsTakenAndAnUnknownOneIsRefused() {
        server.acquireLease(SMALL, SESSION);
        assertThat(server.lockHeldWhileReadingProfile).containsExactly(false);
        assertThat(server.grantedLeaseRecords.getFirst().profile()).isEqualTo(PROFILES.get(SMALL));

        assertThatThrownBy(() -> server.acquireLease(new ModelProfileId("unknown"), SESSION))
                .isInstanceOf(UnknownProfileException.class);
        assertThat(server.grantedLeaseRecords).hasSize(1);
    }

    @Test
    void aSessionWhoseLeaseEndedGetsANewOne() {
        final var first = server.acquireLease(SMALL, SESSION);
        server.releaseLease(first.lease().id());
        final var next = server.acquireLease(SMALL, SESSION);
        assertThat(next.created()).isTrue();
        assertThat(next.lease().id()).isNotEqualTo(first.lease().id());
    }

    @Test
    void theActiveLeasesCanBeFilteredByProfileAndSession() {
        final var small = server.acquireLease(SMALL, SESSION).lease();
        final var large = server.acquireLease(LARGE, SESSION).lease();
        final var otherSmall = server.acquireLease(SMALL, OTHER_SESSION).lease();
        server.releaseLease(large.id());
        assertThat(ids(server.leases(null, null))).containsExactly(small.id(), otherSmall.id());
        assertThat(ids(server.leases(SMALL, null))).containsExactly(small.id(), otherSmall.id());
        assertThat(ids(server.leases(null, OTHER_SESSION))).containsExactly(otherSmall.id());
        assertThat(ids(server.leases(SMALL, SESSION))).containsExactly(small.id());
        assertThat(server.leases(LARGE, null)).isEmpty();
        assertThat(server.activeLeaseIds(SMALL)).containsExactly(small.id(), otherSmall.id());
        assertThat(server.activeLeaseRecords())
                .extracting(LeaseRecord::id)
                .containsExactly(small.id(), otherSmall.id());
    }

    @Test
    void aLeaseIsReleasedOrEvictedOnceAndStaysSo() {
        final var released = server.acquireLease(SMALL, SESSION).lease();
        final var evicted = server.acquireLease(LARGE, SESSION).lease();
        server.releaseLease(released.id());
        assertThat(server.evictLease(evicted.id()).state()).isEqualTo(EVICTED);
        assertThat(server.evictLease(released.id()).state()).isEqualTo(RELEASED);
        assertThat(server.lease(released.id()).state()).isEqualTo(RELEASED);
    }

    @Test
    void anUnknownLeaseIsRefused() {
        final var unknown = new LeaseId("lease-none");
        assertThatThrownBy(() -> server.lease(unknown))
                .isInstanceOf(UnknownLeaseException.class)
                .hasMessage("Unknown lease: lease-none");
        assertThatThrownBy(() -> server.releaseLease(unknown))
                .isInstanceOf(UnknownLeaseException.class);
        assertThatThrownBy(() -> server.evictLease(unknown))
                .isInstanceOf(UnknownLeaseException.class);
        assertThatThrownBy(() -> server.activeLeaseRecord(unknown))
                .isInstanceOf(UnknownLeaseException.class);
    }

    @Test
    void aChatOnlyGetsAnActiveLease() {
        final var lease = server.acquireLease(SMALL, SESSION).lease();
        assertThat(server.activeLeaseRecord(lease.id()).id()).isEqualTo(lease.id());
        server.evictLease(lease.id());
        assertThatThrownBy(() -> server.activeLeaseRecord(lease.id()))
                .isInstanceOf(LeaseInactiveException.class)
                .hasMessage("Lease " + lease.id() + " is evicted");
    }

    @Test
    void aLoadingLeaseBecomesReadyAndCollectsUsage() {
        final var leaseRecord = server.activeLeaseRecord(
                server.acquireLease(SMALL, SESSION).lease().id()
        );
        assertThat(server.isLoading(leaseRecord)).isTrue();
        server.markReady(leaseRecord);
        assertThat(server.isLoading(leaseRecord)).isFalse();
        server.addUsage(leaseRecord, 10, 2, 3, true);
        assertThat(server.lease(leaseRecord.id()).usage())
                .isEqualTo(new LeaseSnapshot.TokenUsage(10, 2, 3, true));
    }

    @Test
    void theStateReportsOnlyTheMostRecentLeases() {
        final var oldest = server.acquireLease(SMALL, SESSION).lease();
        final var middle = server.acquireLease(LARGE, SESSION).lease();
        final var newest = server.acquireLease(SMALL, OTHER_SESSION).lease();
        assertThat(ids(server.allLeases())).containsExactly(oldest.id(), middle.id(), newest.id());
        assertThat(ids(server.recentLeases())).containsExactly(middle.id(), newest.id());
    }

    @Test
    void fewerLeasesThanTheLimitAreAllRecent() {
        final var only = server.acquireLease(SMALL, SESSION).lease();
        assertThat(ids(server.recentLeases())).containsExactly(only.id());
    }

    @Test
    void theSpendIsEveryLeasesUsageAtItsOwnPrices() {
        server.acquireLease(SMALL, SESSION);
        server.acquireLease(LARGE, SESSION);
        server.acquireLease(SMALL, OTHER_SESSION);
        server.grantedLeaseRecords.forEach(
                leaseRecord -> server.addUsage(leaseRecord, 1_000_000, 0, 0, false)
        );
        assertThat(server.spendUsd()).isCloseTo(1.0 + 3.0 + 1.0, within(1e-9));
    }

    @Test
    void aCompletionIsRelayedEventByEventAndTheUsageItReportsCounts() throws IOException {
        final var upstream = FakeUpstream.sending(HELLO, USAGE, FINISHED);

        assertThat(relay(upstream)).isEqualTo("data: hello\n\ndata: usage\n\ndata: done\n\n");
        assertThat(usage()).isEqualTo(new TokenUsage(100, 20, 50, false));
        assertThat(upstream.closed).isTrue();
    }

    /**
     * #428: a usage report is the completion's total so far, so a server that reports it on every chunk, as Nebius does,
     * counts once: its last report.
     */
    @Test
    void aCompletionWhoseEveryChunkReportsUsageCountsItsLastReportOnce() throws IOException {
        final var helloSoFar = new UpstreamChatEvent("data: hello\n\n", CHUNK, new Usage(100, 20, 1), 5);
        final var moreSoFar = new UpstreamChatEvent("data: more\n\n", CHUNK, new Usage(100, 20, 2), 4);

        relay(FakeUpstream.sending(helloSoFar, moreSoFar, USAGE, FINISHED));

        assertThat(usage()).isEqualTo(new TokenUsage(100, 20, 50, false));
    }

    /** A server that reports no usage gets an estimate: the prompt's characters, and the completion's. */
    @Test
    void aCompletionWithoutUsageIsEstimatedFromItsCharacters() throws IOException {
        relay(FakeUpstream.sending(HELLO, HELLO, FINISHED));

        assertThat(usage()).isEqualTo(new TokenUsage(
                TokenEstimates.fromChars(CHAT_REQUEST.promptChars()),
                0,
                TokenEstimates.fromChars(10),
                true
        ));
    }

    @Test
    void theServersErrorEventEndsTheCompletion() throws IOException {
        assertThat(relay(FakeUpstream.sending(HELLO, FAILED)))
                .isEqualTo("data: hello\n\ndata: failed\n\n");
    }

    /** #116: once DECK has sent an event, a failure becomes an error event, and the stream ends without [DONE]. */
    @Test
    void aStreamThatFailsAfterAnEventEndsWithAnErrorEvent(
            final CapturedOutput output
    ) throws IOException {
        assertThat(relay(FakeUpstream.sending(HELLO)))
                .isEqualTo(
                        "data: hello\n\n" + errorEvent(SERVER_LABEL + "'s stream ended before the completion did")
                );

        final var brokenUpstream = FakeUpstream.breakingAfter(HELLO);
        assertThat(relay(brokenUpstream))
                .isEqualTo("data: hello\n\n" + errorEvent(SERVER_LABEL + "'s stream broke off"));
        assertThat(brokenUpstream.closed).isTrue();
        assertThat(output)
                .contains("ended with an error event: " + SERVER_LABEL + "'s stream broke off");
    }

    /** Before DECK has sent anything, a failure is thrown, so the caller gets a 502 instead of an empty 200. */
    @Test
    void aStreamThatFailsBeforeAnyEventThrowsAndSendsNothing() {
        final var out = new ByteArrayOutputStream();
        final var emptyUpstream = FakeUpstream.sending();
        assertThatThrownBy(() -> chatStream(emptyUpstream).writeTo(out))
                .isInstanceOf(UpstreamStreamFailedException.class)
                .hasMessage(SERVER_LABEL + "'s stream ended before the completion did");

        final var brokenUpstream = FakeUpstream.breakingAfter();
        assertThatThrownBy(() -> chatStream(brokenUpstream).writeTo(out))
                .isInstanceOf(UpstreamStreamFailedException.class)
                .hasMessage(SERVER_LABEL + "'s stream broke off");

        assertThat(out.size()).isZero();
        assertThat(emptyUpstream.closed).isTrue();
        assertThat(brokenUpstream.closed).isTrue();
    }

    /** A chat on a new lease, relayed from {@code upstream}. */
    private ChatStream chatStream(final UpstreamChatStream upstream) {
        server.acquireLease(SMALL, SESSION);
        return server.relayCompletion(
                server.grantedLeaseRecords.getLast(),
                CHAT_REQUEST,
                SERVER_LABEL,
                upstream
        );
    }

    /** What a chat on a new lease, relayed from {@code upstream}, sends its caller. */
    private String relay(final UpstreamChatStream upstream) throws IOException {
        final var out = new ByteArrayOutputStream();
        chatStream(upstream).writeTo(out);
        return out.toString(UTF_8);
    }

    /** The usage of the last lease granted. */
    private TokenUsage usage() {
        return server.grantedLeaseRecords.getLast()
                .snapshot()
                .usage();
    }

    private static String errorEvent(final String message) {
        return DeckApiMapper.errorEvent(JSON, message, "upstream_error");
    }

    private static ModelProfile profile(final ModelProfileId profileId, final TokenPrices prices) {
        return new ModelProfile(
                profileId,
                new ModelName(profileId.value()),
                32768,
                null,
                null,
                new ModelName(profileId.value()),
                prices,
                null
        );
    }

    private static List<LeaseId> ids(final List<LeaseSnapshot> leases) {
        return leases.stream()
                .map(LeaseSnapshot::id)
                .toList();
    }

    /** A server with unbounded capacity, whose leases start loading. */
    private static final class GrantingServer extends AbstractDeckServer {
        final List<LeaseRecord> grantedLeaseRecords = new ArrayList<>();

        GrantingServer() {
            super(
                    new DeckProperties(new ServerName("test"), "deck-key", RECENT_LEASES),
                    JSON
            );
        }

        /** Whether the lock was held while a profile was read, once one has been. */
        final List<Boolean> lockHeldWhileReadingProfile = new ArrayList<>();

        @Override
        protected ModelProfile profileOnOffer(final ModelProfileId profileId) {
            lockHeldWhileReadingProfile.add(Thread.holdsLock(lock));
            final var profile = PROFILES.get(profileId);
            if (profile == null) {
                throw new UnknownProfileException(profileId);
            }
            return profile;
        }

        @Override
        protected LeaseRecord grantLease(final ModelProfile profile, final SessionRef sessionRef) {
            final var leaseRecord = registerLease(profile, sessionRef, LOADING);
            grantedLeaseRecords.add(leaseRecord);
            return leaseRecord;
        }

        @Override
        public OfferedProfiles modelProfiles() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServerState state() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChatStream openChatStream(
                final LeaseId leaseId,
                final @Nullable String providerAuthorization,
                final ChatRequest chatRequest
        ) {
            throw new UnsupportedOperationException();
        }
    }

    /** A server behind DECK, in DECK's own terms: it sends its events, then ends or breaks off. */
    private static final class FakeUpstream implements UpstreamChatStream {
        private final Iterator<UpstreamChatEvent> events;
        private final boolean breaksOff;
        boolean closed;

        private FakeUpstream(final List<UpstreamChatEvent> events, final boolean breaksOff) {
            this.events = events.iterator();
            this.breaksOff = breaksOff;
        }

        static FakeUpstream sending(final UpstreamChatEvent... events) {
            return new FakeUpstream(List.of(events), false);
        }

        static FakeUpstream breakingAfter(final UpstreamChatEvent... events) {
            return new FakeUpstream(List.of(events), true);
        }

        @Override
        public @Nullable UpstreamChatEvent nextEvent() {
            if (events.hasNext()) {
                return events.next();
            }
            if (breaksOff) {
                throw new UpstreamStreamFailedException(SERVER_LABEL + "'s stream broke off");
            }
            return null;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
