package com.strgmai.deck.local.service.capacity;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.LifecycleState.DISABLED;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static com.strgmai.worker.api.model.ModelFileState.PRESENT;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.LifecycleState;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.LeaseId;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.LinkState;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The rules that choose workers for a lease, on snapshots built here: {@code LocalCapacityTest} covers them through the
 * view that takes the snapshots.
 */
class WorkerChoiceTest {
    private static final Instant EARLIER = Instant.parse("2026-12-12T10:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-12T11:00:00Z");
    private static final WorkerId BOARD_1 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")
    );
    private static final ModelProfileId SMALL = new ModelProfileId("boards/qwen3-8b");
    private static final ModelProfileId LARGE = new ModelProfileId("boards/qwen3.8-27b");
    /** The large profile's model, by its upstream name, which is its workers' name for it (D403). */
    private static final WorkerModelName LARGE_MODEL = new WorkerModelName("qwen3.8-27b");
    private static final LocalProfileNeeds TEN_GIB = new LocalProfileNeeds(LLAMA_CPP, gib(10));
    private static final Map<Engine, Path> LLAMA_CPP_KEYS = Map.of(LLAMA_CPP, Path.of("/etc/deck/inference.key"));
    private static final Worker BOARD = new Worker(
            BOARD_1,
            new WorkerName("board-1"),
            URI.create("http://192.0.2.11:8083"),
            Path.of("/etc/deck/board-1.key"),
            gib(14),
            ACTIVE,
            Map.of(LLAMA_CPP, Path.of("/etc/deck/inference.key"))
    );

    /** The snapshot is the choice's own: what it was taken from may change afterwards without changing the choice. */
    @Test
    void aSnapshotIsUnchangedByLaterChangesToWhatItWasTakenFrom() {
        final List<Worker> workers = new ArrayList<>(List.of(BOARD));
        final Map<WorkerId, FreeMemoryBytes> readings = new HashMap<>(
                Map.of(BOARD_1, new FreeMemoryBytes(gib(14).value()))
        );
        final Set<Refusal> refusedByBoard = new HashSet<>();
        final Map<WorkerId, Set<Refusal>> refusals = new HashMap<>(Map.of(BOARD_1, refusedByBoard));
        final var choice = new WorkerChoice(
                workers,
                List.of(),
                readings,
                keptReportsOf(workers, workers, linksUpOn(workers)),
                refusals
        );

        workers.clear();
        readings.clear();
        refusedByBoard.add(new Refusal(LARGE, MAIN));

        assertThat(choice.placementFor(LARGE, LARGE_MODEL, TEN_GIB, ExcludedWorkers.NONE))
                .hasValueSatisfying(chosen -> assertThat(chosen.worker()).isEqualTo(BOARD));
    }

    /**
     * A board with 14 GiB that holds two 6 GiB instances, one idle and one leased. 8 GiB more: stopping the idle one is
     * enough. 14 GiB: it isn't, and the leased one's lease is the one in the way. The idle one is free for a new lease.
     */
    @Test
    void anIdleInstanceIsStoppedForRoomAndALeasedOneIsInTheWay() {
        final var idle = facts(1, null, EARLIER);
        final var leased = facts(2, new LeaseId("lease-held"), LATER);
        final var choice = new WorkerChoice(
                List.of(BOARD),
                List.of(idle, leased),
                Map.of(BOARD_1, new FreeMemoryBytes(gib(2).value())),
                keptReportsOf(List.of(BOARD), List.of(BOARD), linksUpOn(List.of(BOARD))),
                Map.of()
        );
        final var eightGib = new LocalProfileNeeds(LLAMA_CPP, gib(8));
        final var fourteenGib = new LocalProfileNeeds(LLAMA_CPP, gib(14));

        assertThat(choice.placementFor(LARGE, LARGE_MODEL, eightGib, ExcludedWorkers.NONE))
                .hasValueSatisfying(chosen -> assertThat(chosen.victimIds()).containsExactly(idle.id()));
        assertThat(choice.leasesInTheWay(LARGE, LARGE_MODEL, eightGib)).isEmpty();
        assertThat(choice.placementFor(LARGE, LARGE_MODEL, fourteenGib, ExcludedWorkers.NONE))
                .isEmpty();
        assertThat(choice.leasesInTheWay(LARGE, LARGE_MODEL, fourteenGib))
                .containsExactly(new LeaseId("lease-held"));
        assertThat(choice.freeInstanceOf(SMALL, new SessionRef("agent-a/s-1"))).contains(idle.id());
    }

    /**
     * A 16 GiB model on three 16 GiB boards with 10, 8 and 6 GiB free, and 1 GiB of overhead for each extra board: two
     * boards hold 18 GiB of the 17 needed, so it's split over the two with the most free memory. The helper takes 8/18 of
     * the 17 GiB, the MAIN part the rest, on the board with the most free memory, and the shares add up to 1.
     */
    @Test
    void aModelTooBigForOneBoardIsSplitOverTheFewestBoardsWithTheMostFreeMemory() {
        final var choice = choiceOver(Map.of(board(1), gib(10), board(2), gib(8), board(3), gib(6)));

        final var parts = splitOf(choice, gib(16)).orElseThrow();

        final long helperMemory = gib(17).value() * 8 / 18;
        assertThat(parts)
                .extracting(
                        ModelInstancePart::workerId,
                        ModelInstancePart::role,
                        part -> part.memoryBytes().value()
                )
                .containsExactly(
                        tuple(board(1).id(), MAIN, gib(17).value() - helperMemory),
                        tuple(board(2).id(), HELPER, helperMemory)
                );
        assertThat(parts.getLast().share().value()).isCloseTo(8.0 / 18, within(1e-9));
        assertThat(parts.stream()
                .mapToDouble(part -> part.share().value())
                .sum())
                .isCloseTo(1, within(1e-9));
    }

    /**
     * A 20 GiB model on the same boards: two hold 18 GiB of the 21 GiB a split over two needs, so the split goes over all
     * three, which hold 24 of the 22 GiB needed. A 30 GiB model doesn't fit even on all three.
     */
    @Test
    void aThirdBoardIsUsedOnlyWhenTwoCantHoldTheModel() {
        final var choice = choiceOver(Map.of(board(1), gib(10), board(2), gib(8), board(3), gib(6)));

        final var parts = splitOf(choice, gib(20)).orElseThrow();

        assertThat(parts)
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(
                        tuple(board(1).id(), MAIN),
                        tuple(board(2).id(), HELPER),
                        tuple(board(3).id(), HELPER)
                );
        assertThat(parts.stream()
                .mapToLong(part -> part.memoryBytes().value())
                .sum())
                .isEqualTo(gib(22).value());
        assertThat(splitOf(choice, gib(30))).isEmpty();
    }

    /**
     * Only a board that could take a part takes one: of eight boards, one refused both roles, one gave no reading, one
     * is excluded, one has no more free memory than the overhead, one is disabled and one is authorized for no engine.
     * The split goes over the board with 10 GiB free and the one with 6 GiB, although the others have more.
     */
    @Test
    void onlyBoardsThatCouldTakeAPartAreUsedForASplit() {
        final var refusing = board(2);
        final var unread = board(3);
        final var excluded = board(4);
        final var nearlyFull = board(5);
        final var disabled = board(7, DISABLED, LLAMA_CPP_KEYS);
        final var withoutEngine = board(8, ACTIVE, Map.of());
        final var boards = List.of(
                board(1),
                refusing,
                unread,
                excluded,
                nearlyFull,
                board(6),
                disabled,
                withoutEngine
        );
        final var choice = new WorkerChoice(
                boards,
                List.of(),
                readingsOf(Map.ofEntries(
                        Map.entry(board(1), gib(10)),
                        Map.entry(refusing, gib(9)),
                        Map.entry(excluded, gib(9)),
                        Map.entry(nearlyFull, gib(1)),
                        Map.entry(board(6), gib(6)),
                        Map.entry(disabled, gib(9)),
                        Map.entry(withoutEngine, gib(9))
                )),
                keptReportsOf(boards, boards, linksUpOn(boards)),
                Map.of(refusing.id(), Set.of(new Refusal(LARGE, MAIN), new Refusal(LARGE, HELPER)))
        );

        final var parts = choice.splitFor(
                        LARGE,
                        LARGE_MODEL,
                        new LocalProfileNeeds(LLAMA_CPP, gib(14)),
                        gib(1),
                        ExcludedWorkers.NONE.withEveryPartOf(excluded.id())
                )
                .orElseThrow()
                .parts();

        assertThat(parts)
                .extracting(ModelInstancePart::workerId)
                .containsExactly(board(1).id(), board(6).id());
    }

    /**
     * Two boards with 10 and 7 GiB free hold a 16 GiB model's split exactly, with its 1 GiB of overhead: each part takes
     * all of its board's free memory.
     */
    @Test
    void aSplitThatNeedsExactlyTheFreeMemoryFits() {
        final var choice = choiceOver(Map.of(board(1), gib(10), board(2), gib(7)));

        final var parts = splitOf(choice, gib(16)).orElseThrow();

        assertThat(parts)
                .extracting(ModelInstancePart::workerId, part -> part.memoryBytes().value())
                .containsExactly(tuple(board(1).id(), gib(10).value()), tuple(board(2).id(), gib(7).value()));
    }

    /** An instance already planned on the board with the most free memory counts: the MAIN part goes on the other. */
    @Test
    void theMainPartGoesOnTheBoardWithTheMostFreeMemoryLessWhatsPlannedThere() {
        final var planned = new InstanceFacts(
                new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d09")),
                SMALL,
                List.of(new ModelInstancePart(board(1).id(), MAIN, gib(4), Share.WHOLE)),
                PLANNED,
                false,
                false,
                true,
                new LeaseId("lease-planned"),
                EARLIER,
                null
        );
        final var choice = new WorkerChoice(
                List.of(board(1), board(2)),
                List.of(planned),
                readingsOf(Map.of(board(1), gib(12), board(2), gib(10))),
                keptReportsOf(
                        List.of(board(1), board(2)),
                        List.of(board(1), board(2)),
                        linksUpOn(List.of(board(1), board(2)))
                ),
                Map.of()
        );

        final var parts = splitOf(choice, gib(16)).orElseThrow();

        assertThat(parts)
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(board(2).id(), MAIN), tuple(board(1).id(), HELPER));
    }

    /** Boards with free memory enough for a split stop nothing, though each runs an idle instance it could stop. */
    @Test
    void aSplitOverFreeMemoryStopsNothing() {
        final var choice = choiceWith(
                Map.of(board(1), gib(12), board(2), gib(13)),
                List.of(idle(1, EARLIER, part(1, gib(4))), idle(2, EARLIER, part(2, gib(4))))
        );

        assertThat(splitChoiceOf(choice, gib(20)).victimIds()).isEmpty();
    }

    /**
     * Boards with 8 GiB free each can't hold a 20 GiB split, but can once idle instances stop: on board 1 the older of two
     * 3 GiB instances is enough, and the newer one stays; on board 2 its 6 GiB instance goes.
     */
    @Test
    void aSplitThatMustMakeRoomStopsTheOldestIdleInstancesItNeedsOnEachBoard() {
        final var older = idle(1, EARLIER, part(1, gib(3)));
        final var newer = idle(2, LATER, part(1, gib(3)));
        final var onBoard2 = idle(3, EARLIER, part(2, gib(6)));
        final var choice = choiceWith(Map.of(board(1), gib(8), board(2), gib(8)), List.of(older, newer, onBoard2));

        assertThat(splitChoiceOf(choice, gib(20)).victimIds()).containsExactly(older.id(), onBoard2.id());
    }

    /** An idle split instance on both boards, stopped for the first part, frees memory on both: it's named once. */
    @Test
    void anIdleSplitInstanceStoppedForOnePartCountsOnEveryBoard() {
        final var idleSplit = idle(1, EARLIER, part(1, gib(6)), part(2, gib(6)));
        final var choice = choiceWith(Map.of(board(1), gib(8), board(2), gib(8)), List.of(idleSplit));

        assertThat(splitChoiceOf(choice, gib(20)).victimIds()).containsExactly(idleSplit.id());
    }

    /**
     * A board with no more free memory than the overhead each extra board adds to a split gives the split nothing, so it
     * takes no part, even of a model that small; a byte more, and it can.
     */
    @Test
    void aBoardWithNoMoreFreeThanTheOverheadTakesNoPartOfASplit() {
        final var needs = new LocalProfileNeeds(LLAMA_CPP, gib(1));
        final var aByteMore = new MemoryBytes(gib(1).value() + 1);
        final var justTheOverhead = choiceWith(Map.of(board(1), gib(1), board(2), gib(1)), List.of());
        final var aByteMoreThanTheOverhead = choiceWith(Map.of(board(1), aByteMore, board(2), aByteMore), List.of());

        assertThat(justTheOverhead.splitFor(
                LARGE,
                LARGE_MODEL,
                needs,
                gib(1),
                ExcludedWorkers.NONE
        )).isEmpty();
        assertThat(aByteMoreThanTheOverhead.splitFor(
                LARGE,
                LARGE_MODEL,
                needs,
                gib(1),
                ExcludedWorkers.NONE
        ))
                .isPresent();
    }

    /** A split's MAIN part goes on the board holding the model's files, though another has more free memory (D419). */
    @Test
    void aSplitsMainPartGoesOnTheHolderThoughAnotherHasMoreFreeMemory() {
        final var choice = choiceOver(
                Map.of(board(1), gib(12), board(2), gib(10)),
                Set.of(board(2))
        );

        assertThat(splitOf(choice, gib(14)).orElseThrow())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(board(2).id(), MAIN), tuple(board(1).id(), HELPER));
    }

    /**
     * A split takes the fewest boards that include one holding the files: the holder, however little free memory it has
     * beyond the overhead, and the others with the most.
     */
    @Test
    void aSplitTakesTheFewestBoardsThatIncludeAHolder() {
        final var choice = choiceOver(
                Map.of(board(1), gib(12), board(2), gib(11), board(3), gib(4)),
                Set.of(board(3))
        );

        assertThat(splitOf(choice, gib(14)).orElseThrow())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(board(3).id(), MAIN), tuple(board(1).id(), HELPER));
    }

    /**
     * A model one worker could hold alone isn't split, even when that worker lacks the files: a split slows every
     * token, a copy costs once (D270, D420). A one-worker instance still goes only on a worker holding the files.
     */
    @Test
    void aModelOneWorkerCouldHoldAloneIsntSplitEvenWithoutItsFiles() {
        final var big = board(1, gib(16));
        final var small = board(2, gib(10));
        final var needs = new LocalProfileNeeds(LLAMA_CPP, gib(12));
        final var smallHolds = choiceOver(Map.of(big, gib(14), small, gib(8)), Set.of(small));

        assertThat(smallHolds.fitsOneWorkerThatMayTakeIt(LARGE, needs)).isTrue();
        assertThat(smallHolds.fitsOneWorkerHoldingModelFiles(LARGE, LARGE_MODEL, needs)).isFalse();
    }

    /** A holder that refused the profile's MAIN part doesn't stop a split over the others, as the offer expects. */
    @Test
    void aHolderThatRefusedTheMainPartDoesntStopASplit() {
        final var refusing = board(1, gib(16));
        final var small = board(2, gib(10));
        final var other = board(3, gib(10));
        final var choice = choiceOver(
                Map.of(refusing, gib(14), small, gib(8), other, gib(14)),
                Set.of(refusing, small),
                Set.of(refusing, small, other),
                Map.of(refusing.id(), Set.of(new Refusal(LARGE, MAIN)))
        );
        final var needs = new LocalProfileNeeds(LLAMA_CPP, gib(12));

        assertThat(choice.fitsOneWorkerThatMayTakeIt(LARGE, needs)).isFalse();
        assertThat(choice.couldSplit(LARGE, LARGE_MODEL, needs, gib(1))).isTrue();
    }

    /**
     * A board whose program reports running no engine takes no HELPER part, though it has the most free memory (D421).
     */
    @Test
    void aSplitSkipsABoardThatReportsNoEngine() {
        final var holder = board(1);
        final var withoutEngine = board(2);
        final var other = board(3);
        final var choice = choiceOver(
                Map.of(holder, gib(10), withoutEngine, gib(14), other, gib(12)),
                Set.of(holder),
                Set.of(holder, other),
                Map.of()
        );

        assertThat(splitOf(choice, gib(14)).orElseThrow())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(holder.id(), MAIN), tuple(other.id(), HELPER));
    }

    /**
     * With the only other board reporting no engine, no split could ever hold the model, so it isn't offered (D421).
     */
    @Test
    void noSplitCouldHoldAModelWhenTheOnlyOtherBoardReportsNoEngine() {
        final var holder = board(1);
        final var withoutEngine = board(2);
        final var needs = new LocalProfileNeeds(LLAMA_CPP, gib(20));
        final var freeMemory = Map.of(holder, gib(14), withoutEngine, gib(14));

        assertThat(choiceOver(freeMemory, Set.of(holder), Set.of(holder, withoutEngine), Map.of())
                .couldSplit(LARGE, LARGE_MODEL, needs, gib(1)))
                .isTrue();
        assertThat(choiceOver(freeMemory, Set.of(holder), Set.of(holder), Map.of())
                .couldSplit(LARGE, LARGE_MODEL, needs, gib(1)))
                .isFalse();
    }

    /** A board whose link is down takes no part of a split, in either role (D429). */
    @Test
    void aSplitLeavesOutABoardWhoseLinkIsDown() {
        final var holder = board(1);
        final var boardWithItsLinkDown = board(2);
        final var other = board(3);
        final var choice = choiceWithTheLinkDownOn(
                Map.of(holder, gib(10), boardWithItsLinkDown, gib(14), other, gib(12)),
                Set.of(holder, boardWithItsLinkDown),
                boardWithItsLinkDown
        );

        assertThat(splitOf(choice, gib(14)).orElseThrow())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(holder.id(), MAIN), tuple(other.id(), HELPER));
    }

    /**
     * With the only other board's link down, the model stays offered, since a link that is down doesn't hide it. But no
     * split is planned until the link is up, and the refusal can name that board (D429).
     */
    @Test
    void aModelThatOnlyASplitOverALinkThatIsDownCouldHoldStaysOffered() {
        final var holder = board(1);
        final var boardWithItsLinkDown = board(2);
        final var choice = choiceWithTheLinkDownOn(
                Map.of(holder, gib(14), boardWithItsLinkDown, gib(14)),
                Set.of(holder),
                boardWithItsLinkDown
        );

        final var needs = new LocalProfileNeeds(LLAMA_CPP, gib(20));

        assertThat(choice.couldSplit(LARGE, LARGE_MODEL, needs, gib(1))).isTrue();
        assertThat(splitOf(choice, gib(20))).isEmpty();
        assertThat(choice.workersWhoseLinkIsDown(LLAMA_CPP))
                .containsExactly(boardWithItsLinkDown.name());
    }

    /** A board whose link is down still takes an instance on one board, which needs no link (D429). */
    @Test
    void aBoardWhoseLinkIsDownStillTakesAnInstanceOnOneBoard() {
        final var boardWithItsLinkDown = board(1);
        final var choice = choiceWithTheLinkDownOn(
                Map.of(boardWithItsLinkDown, gib(14)),
                Set.of(boardWithItsLinkDown),
                boardWithItsLinkDown
        );

        assertThat(choice.placementFor(LARGE, LARGE_MODEL, TEN_GIB, ExcludedWorkers.NONE))
                .map(WorkerChoice.Choice::worker)
                .contains(boardWithItsLinkDown);
    }

    /**
     * A split with a part on a board whose link DECK counts as down takes no new lease and doesn't make its profile
     * LOADED. An instance on that board alone needs no link, so it does both (D429).
     */
    @Test
    void aSplitOverALinkThatIsDownTakesNoNewLeaseButAOneBoardInstanceDoes() {
        final var boards = List.of(board(1), board(2));
        final var linkStates = new HashMap<>(linksUpOn(boards));
        linkStates.put(board(2).id(), DOWN);
        final var split = idle(1, EARLIER, part(1, gib(6)), part(2, gib(6)));
        final var aloneOnBoard2 = new ModelInstancePart(board(2).id(), MAIN, gib(6), Share.WHOLE);
        final var oneBoard = idle(2, LATER, aloneOnBoard2);
        final var session = new SessionRef("agent-a/s-1");

        final var withTheSplitOnly = choiceWith(boards, List.of(split), linkStates);
        assertThat(withTheSplitOnly.freeInstanceOf(SMALL, session)).isEmpty();
        assertThat(withTheSplitOnly.hasLoadedInstanceOf(SMALL)).isFalse();

        final var withBoth = choiceWith(boards, List.of(split, oneBoard), linkStates);
        assertThat(withBoth.freeInstanceOf(SMALL, session)).contains(oneBoard.id());
        assertThat(withBoth.hasLoadedInstanceOf(SMALL)).isTrue();
    }

    /** A board that refused a MAIN start of the profile still takes a HELPER part of its split (D424). */
    @Test
    void aBoardThatRefusedAMainStartStillTakesAHelperPart() {
        final var refusedMain = board(1);
        final var holder = board(2);
        final var choice = choiceOver(
                Map.of(refusedMain, gib(12), holder, gib(10)),
                Set.of(refusedMain, holder),
                Set.of(refusedMain, holder),
                Map.of(refusedMain.id(), Set.of(new Refusal(LARGE, MAIN)))
        );

        assertThat(splitOf(choice, gib(14)).orElseThrow())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(holder.id(), MAIN), tuple(refusedMain.id(), HELPER));
    }

    /**
     * A board that refused a HELPER start of the profile takes no HELPER part, though it has more free memory (D424).
     */
    @Test
    void aBoardThatRefusedAHelperStartTakesNoHelperPart() {
        final var holder = board(1);
        final var refusedHelper = board(2);
        final var other = board(3);
        final var choice = choiceOver(
                Map.of(holder, gib(12), refusedHelper, gib(11), other, gib(10)),
                Set.of(holder),
                Set.of(holder, refusedHelper, other),
                Map.of(refusedHelper.id(), Set.of(new Refusal(LARGE, HELPER)))
        );

        assertThat(splitOf(choice, gib(14)).orElseThrow())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(holder.id(), MAIN), tuple(other.id(), HELPER));
    }

    /** No board holds the model's files: there's no split, whatever the boards' free memory (D419). */
    @Test
    void thereIsNoSplitWithoutABoardHoldingTheFiles() {
        final var choice = choiceOver(Map.of(board(1), gib(12), board(2), gib(12)), Set.of());

        assertThat(splitOf(choice, gib(14))).isEmpty();
    }

    /**
     * A board left out of the MAIN part takes no MAIN part, though its report holds the model's files again. That can
     * happen when a reconciliation reads the files back after a start found them gone. The board still helps a split,
     * because a helper gets its share over the link (D419, D421).
     */
    @Test
    void aBoardLeftOutOfTheMainPartTakesOnlyAHelperPartThoughItHoldsTheFiles() {
        final var leftOut = board(1);
        final var other = board(2);
        final var choice = choiceOver(
                Map.of(leftOut, gib(12), other, gib(10)),
                Set.of(leftOut, other)
        );
        final var excludedWorkers = ExcludedWorkers.NONE.withMainPartOf(leftOut.id());
        final var fourteenGib = new LocalProfileNeeds(LLAMA_CPP, gib(14));
        final var eightGib = new LocalProfileNeeds(LLAMA_CPP, gib(8));

        assertThat(splitOf(choice, gib(14)).orElseThrow())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(leftOut.id(), MAIN), tuple(other.id(), HELPER));
        assertThat(choice.splitFor(LARGE, LARGE_MODEL, fourteenGib, gib(1), excludedWorkers)
                .orElseThrow()
                .parts())
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(other.id(), MAIN), tuple(leftOut.id(), HELPER));
        assertThat(choice.placementFor(LARGE, LARGE_MODEL, eightGib, excludedWorkers))
                .hasValueSatisfying(chosen -> assertThat(chosen.worker()).isEqualTo(other));
    }

    /** A running instance on a disabled board doesn't keep its profile offered: it takes no new lease. */
    @Test
    void aRunningInstanceOnADisabledBoardIsntServing() {
        final var instance = idle(1, EARLIER, part(1, gib(6)));
        final var active = choiceWith(Map.of(board(1), gib(10)), List.of(instance));
        final var disabled = choiceWith(
                Map.of(board(1, DISABLED, LLAMA_CPP_KEYS), gib(10)),
                List.of(instance)
        );

        assertThat(active.hasServingInstanceOf(SMALL)).isTrue();
        assertThat(disabled.hasServingInstanceOf(SMALL)).isFalse();
    }

    /** A snapshot of {@code freeMemory}'s boards, each with that much free by its last reading, and {@code instances}. */
    private static WorkerChoice choiceWith(
            final Map<Worker, MemoryBytes> freeMemory,
            final List<InstanceFacts> instances
    ) {
        final var boards = List.copyOf(freeMemory.keySet());
        return new WorkerChoice(
                boards,
                instances,
                readingsOf(freeMemory),
                keptReportsOf(boards, boards, linksUpOn(boards)),
                Map.of()
        );
    }

    /** The split, with its victims, of the large profile needing {@code memory}, with 1 GiB of overhead per extra board. */
    private static WorkerChoice.SplitChoice splitChoiceOf(final WorkerChoice choice, final MemoryBytes memory) {
        return choice.splitFor(
                        LARGE,
                        LARGE_MODEL,
                        new LocalProfileNeeds(LLAMA_CPP, memory),
                        gib(1),
                        ExcludedWorkers.NONE
                )
                .orElseThrow();
    }

    /** {@code memory} on board {@code number}, as the first part listed, MAIN, or a HELPER after it. */
    private static ModelInstancePart part(final int number, final MemoryBytes memory) {
        return new ModelInstancePart(board(number).id(), number == 1 ? MAIN : HELPER, memory, Share.WHOLE);
    }

    /** A running instance of the small profile with no lease, last used then, with {@code parts}. */
    private static InstanceFacts idle(
            final int number,
            final Instant lastUsedAt,
            final ModelInstancePart... parts
    ) {
        return new InstanceFacts(
                new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d1" + number)),
                SMALL,
                List.of(parts),
                RUNNING,
                true,
                true,
                false,
                null,
                lastUsedAt,
                null
        );
    }

    /** A split of the large profile, which needs {@code memory}, with 1 GiB of overhead for each extra board. */
    private static Optional<List<ModelInstancePart>> splitOf(final WorkerChoice choice, final MemoryBytes memory) {
        return choice.splitFor(
                        LARGE,
                        LARGE_MODEL,
                        new LocalProfileNeeds(LLAMA_CPP, memory),
                        gib(1),
                        ExcludedWorkers.NONE
                )
                .map(WorkerChoice.SplitChoice::parts);
    }

    /** A snapshot of {@code freeMemory}'s boards, each with that much free by its last reading, and nothing on them. */
    private static WorkerChoice choiceOver(final Map<Worker, MemoryBytes> freeMemory) {
        final var boards = List.copyOf(freeMemory.keySet());
        return new WorkerChoice(
                boards,
                List.of(),
                readingsOf(freeMemory),
                keptReportsOf(boards, boards, linksUpOn(boards)),
                Map.of()
        );
    }

    /**
     * A snapshot of {@code freeMemory}'s boards, each with that much free by its last reading and running llama.cpp,
     * with the large profile's model's files only on {@code holders}.
     */
    private static WorkerChoice choiceOver(
            final Map<Worker, MemoryBytes> freeMemory,
            final Set<Worker> holders
    ) {
        return choiceOver(freeMemory, holders, freeMemory.keySet(), Map.of());
    }

    /**
     * A snapshot of {@code freeMemory}'s boards, each with that much free by its last reading, where only
     * {@code reportingLlamaCpp} report running llama.cpp, only {@code holders} hold the large profile's model's files,
     * and the boards in {@code refusedProfiles} refused those profiles.
     */
    private static WorkerChoice choiceOver(
            final Map<Worker, MemoryBytes> freeMemory,
            final Set<Worker> holders,
            final Set<Worker> reportingLlamaCpp,
            final Map<WorkerId, Set<Refusal>> refusals
    ) {
        return new WorkerChoice(
                List.copyOf(freeMemory.keySet()),
                List.of(),
                readingsOf(freeMemory),
                keptReportsOf(
                        List.copyOf(reportingLlamaCpp),
                        List.copyOf(holders),
                        linksUpOn(List.copyOf(freeMemory.keySet()))
                ),
                refusals
        );
    }

    /**
     * A snapshot of {@code freeMemory}'s boards, each running llama.cpp, with that much free by its last reading.
     * Only {@code holders} hold the large profile's model's files, and {@code boardWithItsLinkDown}'s last reading says
     * its link is down.
     */
    private static WorkerChoice choiceWithTheLinkDownOn(
            final Map<Worker, MemoryBytes> freeMemory,
            final Set<Worker> holders,
            final Worker boardWithItsLinkDown
    ) {
        final var boards = List.copyOf(freeMemory.keySet());
        final var linkStates = new HashMap<>(linksUpOn(boards));
        linkStates.put(boardWithItsLinkDown.id(), DOWN);
        return new WorkerChoice(
                boards,
                List.of(),
                readingsOf(freeMemory),
                keptReportsOf(boards, List.copyOf(holders), linkStates),
                Map.of()
        );
    }

    /**
     * A snapshot of {@code boards}, each with 14 GiB free and every report kept, with {@code instances} on them and
     * each board's link as {@code linkStates} says (D429).
     */
    private static WorkerChoice choiceWith(
            final List<Worker> boards,
            final List<InstanceFacts> instances,
            final Map<WorkerId, LinkState> linkStates
    ) {
        return new WorkerChoice(
                boards,
                instances,
                readingsOf(boards.stream().collect(toMap(identity(), board -> gib(14)))),
                keptReportsOf(boards, boards, linkStates),
                Map.of()
        );
    }

    /** Each of {@code boards}' last reading says its link is up (D429). */
    private static Map<WorkerId, LinkState> linksUpOn(final Collection<Worker> boards) {
        return boards.stream()
                .collect(toMap(Worker::id, board -> UP));
    }

    /**
     * What DECK keeps of each board's last reading. {@code runningLlamaCpp} report running llama.cpp, and
     * {@code holders} hold the large profile's model's files. Each board's link is as {@code linkStates} says, down if
     * it says nothing. A board in neither collection has no kept report.
     */
    private static Map<WorkerId, KeptReport> keptReportsOf(
            final Collection<Worker> runningLlamaCpp,
            final Collection<Worker> holders,
            final Map<WorkerId, LinkState> linkStates
    ) {
        final var holderIds = holders.stream()
                .map(Worker::id)
                .collect(toSet());
        final var engineIds = runningLlamaCpp.stream()
                .map(Worker::id)
                .collect(toSet());
        final var largeModelsFiles = new WorkerModelFiles(Map.of(LARGE_MODEL, PRESENT));
        final var noFiles = new WorkerModelFiles(Map.of());
        return Stream.concat(runningLlamaCpp.stream(), holders.stream())
                .map(Worker::id)
                .distinct()
                .collect(toMap(
                        identity(),
                        workerId -> new KeptReport(
                                EARLIER,
                                engineIds.contains(workerId) ? Set.of(LLAMA_CPP) : Set.of(),
                                linkStates.getOrDefault(workerId, DOWN),
                                EARLIER,
                                holderIds.contains(workerId) ? largeModelsFiles : noFiles
                        )
                ));
    }

    /** Each board's last reading of its real free memory: {@code freeMemory}'s. */
    private static Map<WorkerId, FreeMemoryBytes> readingsOf(final Map<Worker, MemoryBytes> freeMemory) {
        return freeMemory.entrySet().stream()
                .collect(toMap(
                        entry -> entry.getKey().id(),
                        entry -> new FreeMemoryBytes(entry.getValue().value())
                ));
    }

    /** An active 16 GiB board, number {@code number}, that runs llama.cpp. */
    private static Worker board(final int number) {
        return board(number, ACTIVE, LLAMA_CPP_KEYS);
    }

    /**
     * A 16 GiB board, number {@code number}, in {@code state}, authorized for the engines of {@code inferenceKeyFiles}.
     */
    private static Worker board(
            final int number,
            final LifecycleState state,
            final Map<Engine, Path> inferenceKeyFiles
    ) {
        return board(number, gib(16), state, inferenceKeyFiles);
    }

    /** An active board of {@code memory} in all, number {@code number}, that runs llama.cpp. */
    private static Worker board(final int number, final MemoryBytes memory) {
        return board(number, memory, ACTIVE, LLAMA_CPP_KEYS);
    }

    private static Worker board(
            final int number,
            final MemoryBytes memory,
            final LifecycleState state,
            final Map<Engine, Path> inferenceKeyFiles
    ) {
        return new Worker(
                new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e60" + number)),
                new WorkerName("board-" + number),
                URI.create("http://192.0.2.2" + number + ":8083"),
                Path.of("/etc/deck/board-" + number + ".key"),
                memory,
                state,
                inferenceKeyFiles
        );
    }

    /** A running 6 GiB instance of the small profile on board 1, serving {@code leaseId} if given, last used then. */
    private static InstanceFacts facts(
            final int number,
            final @Nullable LeaseId leaseId,
            final Instant lastUsedAt
    ) {
        return new InstanceFacts(
                new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d0" + number)),
                SMALL,
                List.of(new ModelInstancePart(BOARD_1, MAIN, gib(6), Share.WHOLE)),
                RUNNING,
                leaseId == null,
                leaseId == null,
                false,
                leaseId,
                lastUsedAt,
                null
        );
    }
}
