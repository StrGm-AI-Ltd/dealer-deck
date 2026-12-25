package com.strgmai.deck.local.acceptance;

import static com.strgmai.deck.local.acceptance.LocalDeckContext.GIB;
import static com.strgmai.deck.local.acceptance.StandInBoard.WORKERS_MODEL_NAME;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.deck.local.service.LocalServer;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.deck.repository.TestDatabase;
import com.strgmai.deck.service.WorkerRepository;
import io.cucumber.java.After;
import io.cucumber.java.Before;
import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The steps of the LOCAL DECK server's scenarios, in the domain model's words: workers, profiles, sessions, leases,
 * instances and chats. Each scenario gets its own instance, and counts the boards' requests from its start; every
 * response DECK gives is checked against the DECK document, and the leases a scenario takes are released when it ends.
 */
public class LocalServerSteps {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .version(HTTP_1_1)
            .build();
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** The id the third session's lease requests are sent under, so its refused request and its later one are one session's. */
    private static final String THIRD_SESSION = "agent-a/third";
    private static final String BOARD_2_WORKER_ID = "019b1a2c-3d4e-7f50-8a61-72b3c4d5e602";
    private static final String CHAT = """
            {"model": "Qwen3-8B", "stream": true, "messages": [{"role": "user", "content": "Hi"}]}""";

    @Autowired
    private WorkerRepository workerRepository;
    @Autowired
    private ModelProfileRepository modelProfileRepository;
    @Autowired
    private LocalServer localServer;
    @Value("${local.server.port}")
    private int port;

    private final List<String> leaseIds = new ArrayList<>();
    /** The leases "two sessions take" in a scenario. */
    private final List<String> twoLeaseIds = new ArrayList<>();
    /** How many instances each board had been asked to start, and chats it had answered, when the scenario began. */
    private final Map<String, Integer> instancesStartedBefore = new HashMap<>();
    private final Map<String, Integer> chatsAnsweredBefore = new HashMap<>();
    private @Nullable String leaseId;
    /** The answer to the scenario's request for a lease that DECK is expected to refuse. */
    private @Nullable Response refusedLease;
    private @Nullable JsonNode offeredProfile;

    private record Response(int status, String body) {
        JsonNode json() {
            return JSON.readTree(body);
        }
    }

    /**
     * Each scenario starts with no instances, whatever the scenarios before it left on the boards, and counts the boards'
     * requests from its start.
     */
    @Before
    public void eachScenarioStartsOverAndCountsItsOwnRequests() {
        StandInBoards.startOver();
        localServer.reconcile();
        List.of("board-1", "board-2").forEach(workerName -> {
            instancesStartedBefore.put(workerName, instancesStarted(workerName));
            chatsAnsweredBefore.put(workerName, chatsAnswered(workerName));
        });
    }

    @After
    public void theScenariosLeasesAreReleased() throws IOException, InterruptedException {
        for (final var heldLeaseId : leaseIds) {
            send("DELETE", "/leases/" + heldLeaseId, null);
        }
    }

    /**
     * Takes board-2 out again after a scenario that needed it, so the deployment has board-1 alone, as SM1's scenarios
     * expect, whichever feature runs first. After the scenario's leases are released, which runs first.
     */
    @After(value = "@two-boards", order = 0)
    public void boardTwoIsTakenOutAgain() {
        TestDatabase.dslContext().execute("""
                DELETE FROM deck.model_instance WHERE id IN
                    (SELECT model_instance_id FROM deck.model_instance_worker WHERE worker_id = '%1$s');
                DELETE FROM deck.worker_engine WHERE worker_id = '%1$s';
                DELETE FROM deck.worker WHERE id = '%1$s';
                """.formatted(BOARD_2_WORKER_ID));
        localServer.reconcile();
    }

    @Given("the LOCAL DECK server has workers {string} and {string}, each with {int} GiB, which run llama.cpp")
    public void theServerHasTwoWorkers(
            final String firstWorkerName,
            final String secondWorkerName,
            final int memoryGib
    ) {
        final var hasSecondWorker = workerRepository.workers().stream()
                .anyMatch(worker -> worker.name().value().equals(secondWorkerName));
        if (!hasSecondWorker) {
            final var migration = LocalDeckContext.workerMigration(
                    secondWorkerName,
                    BOARD_2_WORKER_ID,
                    memoryGib
            );
            TestDatabase.dslContext()
                    .execute(migration);
        }
        localServer.reconcile();
        theServerHasWorker(firstWorkerName, memoryGib);
        theServerHasWorker(secondWorkerName, memoryGib);
    }

    @Given("{string} reads no memory free")
    public void readsNoMemoryFree(final String workerName) {
        StandInBoards.board(workerName).readsFreeMemory(0);
        localServer.reconcile();
    }

    @Given("{string} reads only {int} GiB free, although DECK's records give it room")
    public void readsOnlySomeMemoryFree(
            final String workerName,
            final int freeGib
    ) {
        StandInBoards.board(workerName).readsFreeMemory(freeGib * GIB);
        localServer.reconcile();
    }

    @Given("the last reading of {string} says its link is down")
    public void theLastReadingSaysTheLinkIsDown(final String workerName) {
        StandInBoards.board(workerName).readsItsLink(DOWN);
        localServer.reconcile();
    }

    @When("a session asks for a lease on {string}")
    public void aSessionAsksForALease(
            final String profileName
    ) throws IOException, InterruptedException {
        refusedLease = requestLease(profileName, newSessionRef());
    }

    @Then("DECK refuses the lease, naming {string}, and still offers {string}")
    public void deckRefusesTheLeaseNamingTheWorker(
            final String workerName,
            final String profileName
    ) throws IOException, InterruptedException {
        final var refusal = requireNonNull(refusedLease, "the scenario's request for a lease");
        assertThat(refusal.status()).isEqualTo(409);
        assertThat(refusal.json().path("error").path("type").asString())
                .isEqualTo("lease_conflict");
        assertThat(refusal.json().path("error").path("message").asString())
                .endsWith("A split can't use a worker whose link is down: " + workerName);
        assertThat(offeredProfile(profileName)).isNotNull();
    }

    @Given("only {string} holds the model's files")
    public void onlyOneBoardHoldsTheModelsFiles(final String workerName) {
        List.of("board-1", "board-2").forEach(boardName -> StandInBoards.board(boardName)
                .holdsTheModelsFiles(boardName.equals(workerName)));
        localServer.reconcile();
    }

    @When("two sessions take leases on {string}")
    public void twoSessionsTakeLeases(
            final String profileName
    ) throws IOException, InterruptedException {
        twoLeaseIds.add(takeLease(profileName, newSessionRef()));
        twoLeaseIds.add(takeLease(profileName, newSessionRef()));
    }

    @Then("both leases are ready, with an instance on {string} and one on {string}")
    public void bothLeasesAreReadyOnTwoWorkers(
            final String firstWorkerName,
            final String secondWorkerName
    ) {
        twoLeaseIds.forEach(this::awaitReady);
        assertThat(instancesStartedInTheScenario(firstWorkerName)).isEqualTo(1);
        assertThat(instancesStartedInTheScenario(secondWorkerName)).isEqualTo(1);
    }

    @Then("both leases are ready, with both instances on {string}")
    public void bothLeasesAreReadyOnOneWorker(final String workerName) {
        twoLeaseIds.forEach(this::awaitReady);
        assertThat(instancesStartedInTheScenario(workerName)).isEqualTo(2);
        final var instancesStartedOnBothBoards = instancesStartedInTheScenario("board-1")
                + instancesStartedInTheScenario("board-2");
        assertThat(instancesStartedOnBothBoards).isEqualTo(2);
    }

    @Then("DECK starts the model's main part on {string}, which uses its helper part on {string}")
    public void deckSplitsTheModel(
            final String mainWorkerName,
            final String helperWorkerName
    ) {
        final var mainBoard = StandInBoards.board(mainWorkerName);
        final var helperBoard = StandInBoards.board(helperWorkerName);
        await()
                .atMost(WAIT)
                .until(() -> !splitInstanceIds(mainBoard, helperBoard).isEmpty());
    }

    @And("DECK starts nothing on {string}")
    public void deckStartsNothingOn(final String workerName) {
        assertThat(instancesStartedInTheScenario(workerName)).isZero();
    }

    @Given("the LOCAL DECK server has worker {string}, with {int} GiB, which runs llama.cpp")
    public void theServerHasWorker(
            final String workerName,
            final int memoryGib
    ) {
        assertThat(workerRepository.workers())
                .anySatisfy(worker -> {
                    assertThat(worker.name().value()).isEqualTo(workerName);
                    assertThat(worker.memoryBytes().value()).isEqualTo(memoryGib * GIB);
                    assertThat(worker.inferenceKeyFiles()).containsKey(LLAMA_CPP);
                });
    }

    @And("it offers profile {string}, which needs {int} GiB on llama.cpp")
    public void itOffersProfile(
            final String profileName,
            final int memoryGib
    ) throws IOException, InterruptedException {
        assertThat(modelProfileRepository.profilesOnOffer(now()))
                .anySatisfy(profile -> {
                    assertThat(profile.id().value()).isEqualTo(profileName);
                    assertThat(profile.localNeeds()).isNotNull();
                    assertThat(profile.localNeeds().engine()).isEqualTo(LLAMA_CPP);
                    assertThat(profile.localNeeds().memoryBytes().value()).isEqualTo(memoryGib * GIB);
                });
        offeredProfile = offeredProfile(profileName);
        assertThat(offeredProfile).isNotNull();
    }

    @When("a session takes a lease on {string}")
    public void aSessionTakesALease(final String profileName) throws IOException, InterruptedException {
        leaseId = takeLease(profileName, newSessionRef());
    }

    @Then("DECK starts an instance of the model on {string}")
    public void deckStartsAnInstanceOn(final String workerName) {
        await()
                .atMost(WAIT)
                .until(() -> instancesStartedInTheScenario(workerName) == 1);
    }

    @Then("the lease is ready once the instance runs")
    public void theLeaseIsReady() {
        awaitReady(requiredLeaseId());
    }

    @Then("a chat on the lease is answered by the instance's inference server")
    public void aChatIsAnswered() throws IOException, InterruptedException {
        final var answer = send(
                "POST",
                "/v1/chat/completions",
                CHAT,
                "X-Lease-Id",
                requiredLeaseId()
        );
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body())
                .contains("\"content\":\"Hello\"")
                .contains("\"model\":\"Qwen3-8B\"")
                .endsWith("data: [DONE]\n\n");
        assertThat(chatsAnswered("board-1") - chatsAnsweredBefore.getOrDefault("board-1", 0)).isEqualTo(1);
    }

    @Given("two sessions hold leases on {string}, which fill {string}")
    public void twoSessionsHoldLeases(
            final String profileName,
            final String workerName
    ) throws IOException, InterruptedException {
        final var first = takeLease(profileName, newSessionRef());
        final var second = takeLease(profileName, newSessionRef());
        awaitReady(first);
        awaitReady(second);
        assertThat(workerRepository.workers())
                .extracting(worker -> worker.name().value())
                .containsExactly(workerName);
    }

    @And("a third session's lease on {string} is refused, as no worker has room for it")
    public void aThirdSessionsLeaseIsRefused(
            final String profileName
    ) throws IOException, InterruptedException {
        final var refusal = requestLease(profileName, THIRD_SESSION);
        assertThat(refusal.status()).isEqualTo(409);
        assertThat(refusal.json().path("error").path("type").asString()).isEqualTo("lease_conflict");
    }

    @When("the deployment adds worker {string}, with {int} GiB, which runs llama.cpp")
    public void theDeploymentAddsWorker(
            final String workerName,
            final int memoryGib
    ) {
        // what the deployment's next migration runs, which DECK applies when it starts
        TestDatabase.dslContext()
                .execute(LocalDeckContext.workerMigration(workerName, BOARD_2_WORKER_ID, memoryGib));
    }

    @And("DECK reconciles with its workers")
    public void deckReconciles() {
        StandInBoards.listTheInstancesTheyRun();
        localServer.reconcile();
    }

    @Then("the third session's lease on {string} starts its instance on {string}")
    public void theThirdSessionsLeaseStartsItsInstanceOn(
            final String profileName,
            final String workerName
    ) throws IOException, InterruptedException {
        final var thirdLeaseId = takeLease(profileName, THIRD_SESSION);
        await()
                .atMost(WAIT)
                .until(() -> instancesStartedInTheScenario(workerName) == 1);
        awaitReady(thirdLeaseId);
    }

    @And("{string} is offered as before, so no client has to change")
    public void theProfileIsOfferedAsBefore(
            final String profileName
    ) throws IOException, InterruptedException {
        final var profileNow = offeredProfile(profileName);
        final var profileBefore = offeredProfile;
        assertThat(profileNow).isNotNull();
        assertThat(profileBefore).isNotNull();
        List.of("id", "modelName", "contextWindow", "capabilities", "prices")
                .forEach(field -> assertThat(profileNow.path(field)).as(field).isEqualTo(profileBefore.path(field)));
    }

    private String takeLease(
            final String profileName,
            final String sessionRef
    ) throws IOException, InterruptedException {
        final var lease = requestLease(profileName, sessionRef);
        assertThat(lease.status()).isEqualTo(201);
        final var takenLeaseId = lease.json().path("id").asString();
        leaseIds.add(takenLeaseId);
        return takenLeaseId;
    }

    private Response requestLease(
            final String profileName,
            final String sessionRef
    ) throws IOException, InterruptedException {
        return send(
                "POST",
                "/leases",
                "{\"profileId\": \"%s\", \"sessionRef\": \"%s\"}".formatted(profileName, sessionRef)
        );
    }

    private void awaitReady(final String readyLeaseId) {
        await()
                .atMost(WAIT)
                .until(() -> "ready".equals(send("GET", "/leases/" + readyLeaseId, null).json().path("state").asString()));
    }

    /** The profile as DECK offers it, or null if it doesn't. */
    private @Nullable JsonNode offeredProfile(final String profileName) throws IOException, InterruptedException {
        for (final var profile : send("GET", "/model-profiles", null).json().path("profiles")) {
            if (profileName.equals(profile.path("id").asString())) {
                return profile;
            }
        }
        return null;
    }

    /**
     * The instances whose main part DECK asked {@code mainBoard} to start, using a helper part at {@code helperBoard}'s
     * address, which it asked {@code helperBoard} to start.
     */
    private static List<String> splitInstanceIds(
            final StandInBoard mainBoard,
            final StandInBoard helperBoard
    ) {
        final var helperInstanceIds = helperBoard.partStartRequests(WORKERS_MODEL_NAME, "helper").keySet();
        return mainBoard.partStartRequests(WORKERS_MODEL_NAME, "main").entrySet().stream()
                .filter(mainStart -> helperInstanceIds.contains(mainStart.getKey()))
                .filter(mainStart -> JSON.readTree(mainStart.getValue()).path("helpers").valueStream()
                        .map(helper -> helper.path("address").asString())
                        .toList()
                        .equals(List.of(helperBoard.inferenceServerAddress())))
                .map(Map.Entry::getKey)
                .toList();
    }

    private int instancesStartedInTheScenario(final String workerName) {
        return instancesStarted(workerName) - instancesStartedBefore.getOrDefault(workerName, 0);
    }

    private static int instancesStarted(final String workerName) {
        return StandInBoards.board(workerName).instancesStarted(WORKERS_MODEL_NAME);
    }

    private static int chatsAnswered(final String workerName) {
        return StandInBoards.board(workerName).chatsAnswered(StandInBoards.INFERENCE_KEY, WORKERS_MODEL_NAME);
    }

    private String requiredLeaseId() {
        assertThat(leaseId).as("the scenario's lease").isNotNull();
        return String.valueOf(leaseId);
    }

    private static String newSessionRef() {
        return "agent-a/" + randomUUID();
    }

    /** Sends a request with DECK's key, and {@code headers}, given as names and values in turn. */
    private Response send(
            final String method,
            final String path,
            final @Nullable String body,
            final String... headers
    ) throws IOException, InterruptedException {
        final var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + LocalDeckContext.DECK_KEY);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        for (int headerIndex = 0; headerIndex < headers.length; headerIndex += 2) {
            request.header(headers[headerIndex], headers[headerIndex + 1]);
        }
        final var httpResponse = HTTP_CLIENT.send(request.build(), BodyHandlers.ofString(UTF_8));
        final var response = new Response(httpResponse.statusCode(), httpResponse.body());
        ApiContract.DECK.assertResponse(
                method,
                path,
                response.status(),
                httpResponse.headers().firstValue("Content-Type").orElse(null),
                response.body().isEmpty() ? null : response.body()
        );
        return response;
    }
}
