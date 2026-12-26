package com.strgmai.dealer.ui.view;

import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.joining;

import com.strgmai.dealer.ui.client.DealerClient;
import com.strgmai.dealer.ui.client.DeckClients;
import com.strgmai.dealer.ui.config.UiProperties;
import com.strgmai.dealer.ui.model.ConfiguredClient;
import com.strgmai.dealer.ui.model.DealerSnapshot;
import com.strgmai.dealer.ui.model.Eviction;
import com.strgmai.dealer.ui.model.LeaseRequestSnapshot;
import com.strgmai.dealer.ui.model.SessionSnapshot;
import com.strgmai.deck.client.model.DeckProfileState;
import com.strgmai.deck.client.model.DeckServerState;
import com.strgmai.deck.client.model.DeckWorker;
import com.strgmai.types.ServerName;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.ClientCallable;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The live view: DEALER's queue, sessions and leases, evictions, tokens and cost, and each DECK server's state. */
@Route("")
@PageTitle("DEALER + DECK")
public class DashboardView extends VerticalLayout {
    private static final double MILLIS_PER_SECOND = 1000.0;
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("HH:mm:ss", Locale.ROOT)
            .withZone(ZoneId.systemDefault());

    private final DealerClient dealerClient;
    private final DeckClients deckClients;
    /** How often the browser asks for fresh metrics. */
    private final int refreshMillis;
    private final Span dealerStatus = new Span();
    private final Grid<LeaseRequestSnapshot> queue = new Grid<>();
    private final Grid<SessionSnapshot> sessions = new Grid<>();
    private final Grid<Eviction> evictions = new Grid<>();
    private final Grid<ConfiguredClient> clientGrid = new Grid<>();
    private final Map<ServerName, Grid<DeckProfileState>> profileGrids = new LinkedHashMap<>();
    private final Map<ServerName, Grid<DeckWorker>> workerGrids = new LinkedHashMap<>();
    private final Map<ServerName, Span> deckStatus = new LinkedHashMap<>();

    public DashboardView(
            final DealerClient dealerClient,
            final DeckClients deckClients,
            final UiProperties properties
    ) {
        this.dealerClient = dealerClient;
        this.deckClients = deckClients;
        this.refreshMillis = properties.refreshMillis();
        setWidthFull();
        getStyle().set("font-size", "1.1rem");
        add(new H1("DEALER + DECK: live view"), dealerStatus);

        sessions.addColumn(SessionSnapshot::client).setHeader("Client").setAutoWidth(true);
        sessions.addColumn(SessionSnapshot::sessionId).setHeader("Session").setAutoWidth(true);
        sessions.addColumn(SessionSnapshot::model).setHeader("Model").setAutoWidth(true);
        sessions.addColumn(DashboardView::deckServerOf).setHeader("DECK server").setAutoWidth(true);
        sessions.addColumn(session -> session.profileId() == null ? "-" : session.profileId())
                .setHeader("Profile")
                .setAutoWidth(true);
        sessions.addColumn(SessionSnapshot::leaseState).setHeader("Lease").setAutoWidth(true);
        sessions.addColumn(session -> seconds(session.leaseAge()))
                .setHeader("Lease age")
                .setAutoWidth(true);
        sessions.addColumn(session -> seconds(session.idle())).setHeader("Idle").setAutoWidth(true);
        sessions.addColumn(SessionSnapshot::requests).setHeader("Requests").setAutoWidth(true);
        sessions.addColumn(
                session -> session.promptTokens() + " / " + session.cachedTokens()
                        + " / " + session.completionTokens()
        )
                .setHeader("Tokens (prompt / cached / completion)")
                .setAutoWidth(true);
        // TODO(#104): format money in its own currency, which the API doesn't carry yet; "$" is assumed
        sessions.addColumn(session -> String.format(Locale.ROOT, "$%.6f", session.costUsd()))
                .setHeader("Cost")
                .setAutoWidth(true);
        sessions.setAllRowsVisible(true);

        queue.addColumn(LeaseRequestSnapshot::client).setHeader("Client");
        queue.addColumn(LeaseRequestSnapshot::sessionId).setHeader("Session");
        queue.addColumn(LeaseRequestSnapshot::model).setHeader("Model");
        queue.addColumn(LeaseRequestSnapshot::clientPriority).setHeader("Client priority");
        queue.addColumn(LeaseRequestSnapshot::requestPriority).setHeader("Request priority");
        queue.addColumn(leaseRequest -> seconds(leaseRequest.waiting())).setHeader("Waiting");
        queue.addColumn(
                leaseRequest -> leaseRequest.reservedProfile() == null ? "-" : leaseRequest.reservedProfile()
        )
                .setHeader("Reserved (draining)");
        queue.setAllRowsVisible(true);

        evictions.addColumn(eviction -> TIME.format(eviction.createdAt()))
                .setHeader("Time")
                .setAutoWidth(true);
        evictions.addColumn(eviction -> eviction.victimClient() + " / " + eviction.victimSession())
                .setHeader("Evicted")
                .setAutoWidth(true);
        evictions.addColumn(
                eviction -> eviction.profileId() == null
                        ? eviction.deckServer().value()
                        : eviction.deckServer() + "/" + eviction.profileId()
        )
                .setHeader("From")
                .setAutoWidth(true);
        evictions.addColumn(Eviction::byClient).setHeader("For").setAutoWidth(true);
        evictions.addColumn(Eviction::reason).setHeader("Why").setAutoWidth(true);
        evictions.setAllRowsVisible(true);

        clientGrid.addColumn(ConfiguredClient::name).setHeader("Client");
        clientGrid.addColumn(ConfiguredClient::priority).setHeader("Priority");
        clientGrid.addColumn(client -> client.externalRouting() ? "allowed" : "local only")
                .setHeader("External routing");
        clientGrid.setAllRowsVisible(true);

        add(
                new H3("Sessions and leases"),
                sessions,
                new H3("Queue"),
                queue,
                new H3("Evictions"),
                evictions
        );
        final var decks = new HorizontalLayout();
        decks.setWidthFull();
        deckClients.clientsByName().keySet().forEach(deckName -> {
            final var profiles = new Grid<DeckProfileState>();
            profiles.addColumn(DeckProfileState::id).setHeader("Profile").setAutoWidth(true);
            profiles.addColumn(
                    DashboardView::readinessOf
            )
                    .setHeader("Readiness")
                    .setAutoWidth(true);
            profiles.addColumn(
                    profile -> profile.activeLeases() + " / "
                            + (profile.maxLeases() == null ? "∞" : profile.maxLeases())
            )
                    .setHeader("Leases / budget")
                    .setAutoWidth(true);
            profiles.addColumn(DeckProfileState::contextWindow)
                    .setHeader("Window")
                    .setAutoWidth(true);
            profiles.addColumn(DashboardView::leaseReductions)
                    .setHeader("Lease reductions")
                    .setAutoWidth(true);
            profiles.setAllRowsVisible(true);
            final var workers = new Grid<DeckWorker>();
            workers.addColumn(DeckWorker::id).setHeader("Worker");
            workers.addColumn(DeckWorker::loadedProfile).setHeader("Loaded");
            workers.addColumn(DeckWorker::state).setHeader("State");
            workers.setAllRowsVisible(true);
            final var statusLabel = new Span();
            profileGrids.put(deckName, profiles);
            workerGrids.put(deckName, workers);
            deckStatus.put(deckName, statusLabel);
            final var column = new VerticalLayout(
                    new H3("DECK: " + deckName),
                    statusLabel,
                    profiles,
                    workers
            );
            column.setPadding(false);
            decks.add(column);
        });
        add(decks, new H3("Clients"), clientGrid);
    }

    /**
     * What one refresh read. For DEALER, it holds DEALER's state, or why the state couldn't be read. For each DECK
     * server, it holds the server's state, or null with why the state couldn't be read.
     */
    private record RefreshedMetrics(
            @Nullable DealerSnapshot dealer,
            @Nullable String dealerError,
            Map<ServerName, @Nullable DeckServerState> decks,
            Map<ServerName, String> deckErrors
    ) {}

    @Override
    protected void onAttach(final AttachEvent event) {
        apply(fetchMetrics());
        // A browser-side timer calls tick() every second; each response carries the grid updates.
        getElement().executeJs("const el = $0; clearInterval(el.__dealerTimer);"
                + " el.__dealerTimer = setInterval(() => el.$server.tick(), " + refreshMillis + ");", getElement());
    }

    @Override
    protected void onDetach(final DetachEvent event) {
        // TODO(#117): move to UI polling. This script is dropped with the detached element, so the browser's timer
        // keeps running
        getElement().executeJs("clearInterval($0.__dealerTimer)", getElement());
    }

    @ClientCallable
    public void tick() {
        apply(fetchMetrics());
    }

    /**
     * Reads the metrics APIs. {@link #onAttach} and {@link #tick} both call this method in a request that holds
     * Vaadin's session lock. So the reads run while the session is locked. {@link #apply} then updates the grids, and
     * takes no lock of its own.
     */
    // TODO(#512): read the metrics without holding the session lock, then apply them with UI.access
    private RefreshedMetrics fetchMetrics() {
        DealerSnapshot dealer = null;
        String error = null;
        try {
            dealer = dealerClient.state();
        } catch (Exception exception) {
            error = exception.getMessage();
        }
        final Map<ServerName, @Nullable DeckServerState> decks = new LinkedHashMap<>();
        final Map<ServerName, String> deckErrors = new LinkedHashMap<>();
        deckClients.clientsByName().forEach((deckName, deckClient) -> {
            try {
                decks.put(deckName, deckClient.state());
            } catch (RuntimeException exception) {
                // a failure of one server must not stop the other servers from being refreshed. The failed server's
                // status line says why
                decks.put(deckName, null);
                deckErrors.put(
                        deckName,
                        requireNonNullElse(
                                exception.getMessage(),
                                exception.getClass().getSimpleName()
                        )
                );
            }
        });
        return new RefreshedMetrics(dealer, error, decks, deckErrors);
    }

    private void apply(final RefreshedMetrics refreshedMetrics) {
        final var dealerSnapshot = refreshedMetrics.dealer();
        if (dealerSnapshot != null) {
            sessions.setItems(dealerSnapshot.sessions());
            queue.setItems(dealerSnapshot.queue());
            evictions.setItems(dealerSnapshot.evictions().reversed());
            clientGrid.setItems(dealerSnapshot.clients());
            dealerStatus.setText(
                    "DEALER: %s sessions, %s queued, %s evictions · %s"
                            .formatted(
                                    dealerSnapshot.sessions().size(),
                                    dealerSnapshot.queue().size(),
                                    dealerSnapshot.evictions().size(),
                                    TIME.format(now())
                            )
            );
        } else {
            dealerStatus.setText("DEALER unreachable: " + refreshedMetrics.dealerError());
        }
        refreshedMetrics.decks().forEach((deckName, deck) -> {
            final var statusLabel = requireNonNull(
                    deckStatus.get(deckName),
                    "every configured DECK server has a status label"
            );
            if (deck == null) {
                statusLabel.setText(refreshedMetrics.deckErrors().get(deckName));
                return;
            }
            requireNonNull(
                    profileGrids.get(deckName),
                    "every configured DECK server has a profile grid"
            )
                    .setItems(deck.profiles());
            final var workerGrid = requireNonNull(
                    workerGrids.get(deckName),
                    "every configured DECK server has a worker grid"
            );
            workerGrid.setItems(deck.workers());
            workerGrid.setVisible(!deck.workers().isEmpty());
            // TODO(#104): the spend's own currency, as for the session cost
            final var spend = String.format(Locale.ROOT, "spend $%.6f", deck.spendUsd());
            statusLabel.setText(deck.provider() == null
                    ? "%s · %s".formatted(deck.implementation().getValue(), spend)
                    : "%s · provider %s · %s".formatted(
                            deck.implementation().getValue(),
                            deck.provider(),
                            spend
                    ));
        });
    }

    /** A profile's lease reductions, for example {@code large −1}, or {@code -} if it has none. */
    private static String leaseReductions(final DeckProfileState profile) {
        if (profile.reductions().isEmpty()) {
            return "-";
        }
        return profile.reductions().stream()
                .map(reduction -> reduction.profileId() + " \u2212" + reduction.leases())
                .collect(joining(", "));
    }

    /**
     * A session's DECK server, with its type if known, for example {@code boards (local)}; {@code -} if it has none.
     */
    private static String deckServerOf(final SessionSnapshot session) {
        if (session.deckServer() == null) {
            return "-";
        }
        return session.serverType() == null
                ? session.deckServer().toString()
                : "%s (%s)".formatted(session.deckServer(), session.serverType().getValue());
    }

    /**
     * A profile's readiness, with its loading time while it's unloaded, for example {@code unloaded (45.0 s to load)}.
     */
    private static String readinessOf(final DeckProfileState profile) {
        return profile.readiness() != UNLOADED || profile.loadingTime() == null
                ? profile.readiness().getValue()
                : "%s (%s to load)".formatted(
                        profile.readiness().getValue(),
                        seconds(profile.loadingTime())
                );
    }

    private static String seconds(final @Nullable Duration duration) {
        return duration == null
                ? "-"
                : String.format(Locale.ROOT, "%.1f s", duration.toMillis() / MILLIS_PER_SECOND);
    }
}
