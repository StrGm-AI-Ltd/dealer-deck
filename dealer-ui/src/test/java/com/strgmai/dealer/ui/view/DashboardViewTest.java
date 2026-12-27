package com.strgmai.dealer.ui.view;

import static com.strgmai.dealer.api.model.ServerType.LOCAL;
import static com.strgmai.dealer.api.model.SessionLeaseState.LOADING;
import static com.strgmai.dealer.api.model.SessionLeaseState.NONE;
import static com.strgmai.dealer.api.model.SessionLeaseState.READY;
import static com.strgmai.deck.api.model.Implementation.EXTERNAL;
import static com.strgmai.deck.api.model.Implementation.STUB;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.api.model.WorkerState.LEASED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.strgmai.deck.client.DeckClient;
import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.deck.client.model.DeckProfileState;
import com.strgmai.deck.client.model.DeckProfileState.Reduction;
import com.strgmai.deck.client.model.DeckServerState;
import com.strgmai.deck.client.model.DeckWorker;
import com.strgmai.dealer.ui.client.DealerClient;
import com.strgmai.dealer.ui.client.DeckClients;
import com.strgmai.dealer.ui.config.UiProperties;
import com.strgmai.dealer.ui.config.UiProperties.DealerEndpoint;
import com.strgmai.dealer.ui.model.ConfiguredClient;
import com.strgmai.dealer.ui.model.DealerSnapshot;
import com.strgmai.dealer.ui.model.Eviction;
import com.strgmai.dealer.ui.model.LeaseRequestSnapshot;
import com.strgmai.dealer.ui.model.SessionSnapshot;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ClientName;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.data.provider.KeyMapper;
import com.vaadin.flow.dom.Element;
import com.vaadin.flow.server.VaadinSession;
import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the dashboard shows for DEALER's and each DECK server's state, read the way the browser renders each cell. The
 * browser's own timer is the one thing that only a browser shows; the test checks the script that starts it.
 */
class DashboardViewTest {
    /** DEALER's metrics key, as an {@link ApiKey}. */
    private static final ApiKey METRICS_KEY =
            new ApiKey("metrics-key-of-at-least-32-characters");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant EVICTED_AT = Instant.ofEpochSecond(1795545071);
    private static final Instant LATER_EVICTED_AT = EVICTED_AT.plusSeconds(90);
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("HH:mm:ss", Locale.ROOT)
            .withZone(ZoneId.systemDefault());
    private static final SessionSnapshot LEASED_SESSION = new SessionSnapshot(
            new ClientName("agent-a"),
            new SessionId("s-1"),
            new ModelName("small-a"),
            new ServerName("stub"),
            LOCAL,
            new ModelProfileId("small-a"),
            READY,
            Duration.ofMillis(4200),
            Duration.ofMillis(300),
            3,
            120,
            40,
            60,
            0.00042
    );
    private static final SessionSnapshot NEW_SESSION = new SessionSnapshot(
            new ClientName("agent-b"),
            new SessionId("s-2"),
            null,
            null,
            null,
            null,
            NONE,
            null,
            Duration.ofMillis(1500),
            1,
            0,
            0,
            0,
            0
    );
    private static final SessionSnapshot SESSION_WITHOUT_TYPE = new SessionSnapshot(
            new ClientName("agent-c"),
            new SessionId("s-3"),
            new ModelName("large"),
            new ServerName("stub"),
            null,
            new ModelProfileId("large"),
            LOADING,
            null,
            Duration.ZERO,
            1,
            0,
            0,
            0,
            0
    );
    private static final DealerSnapshot DEALER_STATE = new DealerSnapshot(
            List.of(LEASED_SESSION, NEW_SESSION, SESSION_WITHOUT_TYPE),
            List.of(
                    new LeaseRequestSnapshot(
                            new ClientName("agent-b"),
                            new SessionId("s-2"),
                            new ModelName("large"),
                            new Priority(50),
                            new Priority(70),
                            Duration.ofMillis(1500),
                            "stub/large"
                    ),
                    new LeaseRequestSnapshot(
                            new ClientName("agent-c"),
                            new SessionId("s-4"),
                            new ModelName("small-b"),
                            new Priority(50),
                            new Priority(50),
                            Duration.ofMillis(200),
                            null
                    )
            ),
            List.of(
                    new Eviction(
                            EVICTED_AT,
                            new ClientName("agent-a"),
                            new SessionId("s-0"),
                            new ServerName("stub"),
                            null,
                            new ClientName("vip"),
                            "priority 80 > 50 needs large"
                    ),
                    new Eviction(
                            LATER_EVICTED_AT,
                            new ClientName("agent-b"),
                            new SessionId("s-9"),
                            new ServerName("stub"),
                            new ModelProfileId("small-a"),
                            new ClientName("vip"),
                            "priority 80 > 50 needs large"
                    )
            ),
            List.of(
                    new ConfiguredClient(new ClientName("agent-a"), new Priority(50), true),
                    new ConfiguredClient(new ClientName("agent-b"), new Priority(50), false)
            )
    );
    private static final DeckServerState STUB_STATE = new DeckServerState(STUB, null, 0.0012,
            List.of(new DeckProfileState(new ModelProfileId("small-a"), 32768, LOADED, Duration.ofSeconds(3), 1, 2, List.of(new Reduction(new ModelProfileId("large"), 1))),
                    new DeckProfileState(new ModelProfileId("large"), 131072, UNLOADED, Duration.ofSeconds(12), 0, null,
                            List.of(new Reduction(new ModelProfileId("small-a"), 1), new Reduction(new ModelProfileId("small-b"), 2))),
                    new DeckProfileState(new ModelProfileId("small-b"), 32768, UNLOADED, null, 0, 1, List.of())),
            List.of(new DeckWorker("w1", "small-a", LEASED)));
    private static final DeckServerState EXTERNAL_STATE = new DeckServerState(
            EXTERNAL,
            "nebius",
            0.25,
            List.of(
                    new DeckProfileState(
                            new ModelProfileId("nebius/Qwen3"),
                            262144,
                            LOADED,
                            null,
                            0,
                            null,
                            List.of()
                    )
            ),
            List.of()
    );

    private final DealerClient dealerClient = mock(DealerClient.class);
    private final DeckClient stubClient = mock(DeckClient.class);
    private final DeckClient nebiusClient = mock(DeckClient.class);
    private final DeckClients deckClients = mock(DeckClients.class);
    private Locale defaultLocale = Locale.getDefault();
    private DashboardView view;

    @BeforeEach
    void setUp() {
        // a German default locale writes a decimal comma: the view's numbers must not follow the JVM's locale (#445)
        defaultLocale = Locale.getDefault();
        Locale.setDefault(Locale.GERMANY);
        final var clientsByName = new LinkedHashMap<ServerName, DeckClient>();
        clientsByName.put(new ServerName("stub"), stubClient);
        clientsByName.put(new ServerName("nebius"), nebiusClient);
        when(deckClients.clientsByName()).thenReturn(clientsByName);
        view = new DashboardView(
                dealerClient,
                deckClients,
                new UiProperties(
                        new DealerEndpoint("http://dealer", METRICS_KEY),
                        List.of(),
                        750,
                        1,
                        1
                )
        );
    }

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(defaultLocale);
    }

    @Test
    void dealersSessionsShowTheirLeaseTokensAndCost() {
        when(dealerClient.state()).thenReturn(DEALER_STATE);
        view.tick();
        final var sessions = grid("Sessions and leases", 0);
        assertThat(row(sessions, 0))
                .containsExactly(
                        "agent-a",
                        "s-1",
                        "small-a",
                        "stub (local)",
                        "small-a",
                        "ready",
                        "4.2 s",
                        "0.3 s",
                        "3",
                        "120 / 40 / 60",
                        "$0.000420"
                );
        assertThat(row(sessions, 1))
                .containsExactly(
                        "agent-b",
                        "s-2",
                        "",
                        "-",
                        "-",
                        "none",
                        "-",
                        "1.5 s",
                        "1",
                        "0 / 0 / 0",
                        "$0.000000"
                );
        assertThat(row(sessions, 2).get(3)).isEqualTo("stub");
        assertThat(text(view, 0)).startsWith("DEALER: 3 sessions, 2 queued, 2 evictions · ");
    }

    @Test
    void theQueueEvictionsAndClientsShowWhatDealerReports() {
        when(dealerClient.state()).thenReturn(DEALER_STATE);
        view.tick();
        final var queue = grid("Queue", 0);
        assertThat(row(queue, 0))
                .containsExactly("agent-b", "s-2", "large", "50", "70", "1.5 s", "stub/large");
        assertThat(row(queue, 1).get(6)).isEqualTo("-");
        // the latest eviction comes first; an eviction whose victim had no profile names the server alone
        final var evictions = grid("Evictions", 0);
        assertThat(row(evictions, 0))
                .containsExactly(
                        TIME.format(LATER_EVICTED_AT),
                        "agent-b / s-9",
                        "stub/small-a",
                        "vip",
                        "priority 80 > 50 needs large"
                );
        assertThat(row(evictions, 1).subList(0, 3))
                .containsExactly(TIME.format(EVICTED_AT), "agent-a / s-0", "stub");
        final var clients = grid("Clients", 0);
        assertThat(row(clients, 0)).containsExactly("agent-a", "50", "allowed");
        assertThat(row(clients, 1)).containsExactly("agent-b", "50", "local only");
    }

    @Test
    void eachDeckServerShowsItsProfilesWorkersAndSpendOrThatItsUnreachable() {
        when(dealerClient.state()).thenReturn(DEALER_STATE);
        when(stubClient.state()).thenReturn(STUB_STATE);
        when(nebiusClient.state())
                .thenThrow(
                        new DeckConnectionException(
                                "http://nebius:8082",
                                new ConnectException("Connection refused")
                        )
                );
        view.tick();
        assertThat(sectionText("DECK: stub")).isEqualTo("stub · spend $0.001200");
        final var profiles = grid("DECK: stub", 0);
        assertThat(row(profiles, 0))
                .containsExactly("small-a", "loaded", "1 / 2", "32768", "large −1");
        // when DECK knows the loading time, an unloaded profile says how long it takes to load
        assertThat(row(profiles, 1))
                .containsExactly(
                        "large",
                        "unloaded (12.0 s to load)",
                        "0 / ∞",
                        "131072",
                        "small-a −1, small-b −2"
                );
        assertThat(row(profiles, 2).subList(0, 3)).containsExactly("small-b", "unloaded", "0 / 1");
        final var workers = grid("DECK: stub", 1);
        assertThat(row(workers, 0)).containsExactly("w1", "small-a", "leased");
        assertThat(workers.isVisible()).isTrue();
        // an unreachable server's status line says why, as the client reports it
        assertThat(sectionText("DECK: nebius"))
                .isEqualTo("DECK server at http://nebius:8082 unreachable");
    }

    @Test
    void anExternalDeckServerNamesItsProviderAndHidesItsEmptyWorkers() {
        when(dealerClient.state()).thenReturn(DEALER_STATE);
        when(stubClient.state()).thenReturn(STUB_STATE);
        when(nebiusClient.state()).thenReturn(EXTERNAL_STATE);
        view.tick();
        assertThat(sectionText("DECK: nebius"))
                .isEqualTo("external · provider nebius · spend $0.250000");
        assertThat(row(grid("DECK: nebius", 0), 0))
                .containsExactly("nebius/Qwen3", "loaded", "0 / ∞", "262144", "-");
        assertThat(grid("DECK: nebius", 1).isVisible()).isFalse();
    }

    @Test
    void anUnreachableDealerSaysWhy() {
        when(dealerClient.state()).thenThrow(new ResourceAccessException("Connection refused"));
        view.tick();
        assertThat(text(view, 0)).isEqualTo("DEALER unreachable: Connection refused");
        assertThat(grid("Sessions and leases", 0).getGenericDataView().getItems()).isEmpty();
    }

    /**
     * The view and the row of DECK servers take the page's width. Every grid shows all its rows: the page scrolls, not
     * a grid.
     */
    @Test
    void everyGridShowsAllItsRowsAcrossTheFullWidth() {
        final var grids = descendants(view)
                .filter(Grid.class::isInstance)
                .map(grid -> (Grid<?>) grid)
                .toList();
        // sessions, queue, evictions and clients, and each DECK server's profiles and workers
        assertThat(grids).hasSize(8);
        assertThat(grids).allSatisfy(grid -> assertThat(grid.isAllRowsVisible()).isTrue());
        assertThat(view.getWidth()).isEqualTo("100%");
        assertThat(section("Evictions").get(1).getElement().getStyle().get("width"))
                .isEqualTo("100%");
    }

    /**
     * When the view is attached, it shows the state at once and starts the browser's timer. (Detaching doesn't stop the
     * timer yet: #117.)
     */
    @Test
    void attachingShowsTheStateAndStartsTheBrowsersTimer() {
        when(dealerClient.state()).thenReturn(DEALER_STATE);
        final var ui = new UI();
        // a UI outside a servlet has no session; a mocked session lets the UI queue the scripts that it would send
        ui.getInternals().setSession(mock(VaadinSession.class));
        ui.add(view);
        assertThat(text(view, 0)).startsWith("DEALER: 3 sessions");
        assertThat(pendingScripts(ui))
                .anySatisfy(
                        script -> assertThat(script).contains("setInterval(() => el.$server.tick(), 750)")
                );
    }

    /**
     * The scripts that the UI would send with its next response. An element's scripts wait for the response to be
     * prepared.
     */
    private static List<String> pendingScripts(final UI ui) {
        ui.getInternals().getStateTree().runExecutionsBeforeClientResponse();
        return ui.getInternals().dumpPendingJavaScriptInvocations().stream()
                .map(invocation -> invocation.getInvocation().getExpression())
                .toList();
    }

    /**
     * The {@code index}th grid among the components that follow the heading {@code headingText}, up to the next
     * heading.
     */
    @SuppressWarnings("unchecked")
    private <T> Grid<T> grid(final String headingText, final int index) {
        return (Grid<T>) section(headingText).stream()
                .filter(Grid.class::isInstance)
                .skip(index)
                .findFirst()
                .orElseThrow();
    }

    /** The text of the first span after the heading {@code headingText}: a DECK server's status line. */
    private String sectionText(final String headingText) {
        return section(headingText).stream()
                .filter(Span.class::isInstance)
                .map(span -> ((Span) span).getText())
                .findFirst()
                .orElseThrow();
    }

    /** The text of the {@code index}th span directly in {@code parent}. */
    private static String text(final Component parent, final int index) {
        return parent.getChildren()
                .filter(Span.class::isInstance)
                .map(span -> ((Span) span).getText())
                .skip(index)
                .findFirst()
                .orElseThrow();
    }

    private List<Component> section(final String headingText) {
        final var heading = descendants(view)
                .filter(component -> component instanceof H3 h3 && h3.getText().equals(headingText))
                .findFirst()
                .orElseThrow();
        final var siblings = heading.getParent().orElseThrow().getChildren().toList();
        return siblings.subList(siblings.indexOf(heading) + 1, siblings.size()).stream()
                .takeWhile(component -> !(component instanceof H3))
                .toList();
    }

    private static Stream<Component> descendants(final Component component) {
        return component.getChildren()
                .flatMap(child -> Stream.concat(Stream.of(child), descendants(child)));
    }

    /** A row's cells as the browser gets them, and a null value as an empty cell. */
    private static <T> List<String> row(final Grid<T> grid, final int rowIndex) {
        final var item = grid.getGenericDataView().getItem(rowIndex);
        return grid.getColumns().stream()
                .map(column -> cell(column, item))
                .toList();
    }

    /** What the column's renderer sends the browser for {@code item}: the data the grid generates for the cell. */
    private static <T> String cell(final Grid.Column<T> column, final T item) {
        final var cellData = JSON.createObjectNode();
        column.getRenderer().render(new Element("vaadin-grid-column"), new KeyMapper<>())
                .getDataGenerator()
                .orElseThrow()
                .generateData(item, cellData);
        return cellData.valueStream()
                .findFirst()
                .filter(value -> !value.isNull())
                .map(JsonNode::asString)
                .orElse("");
    }
}
