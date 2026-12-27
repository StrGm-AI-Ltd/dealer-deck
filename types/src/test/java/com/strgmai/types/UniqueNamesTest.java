package com.strgmai.types;

import static com.strgmai.types.UniqueNames.requireUniqueIgnoringCase;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A configuration list's names are each its own, even when case is ignored (D306). */
class UniqueNamesTest {
    /** A list entry as the binder makes it, whose name may be missing. */
    private record Entry(@Nullable ServerName name) {}

    private static List<Entry> serverEntries(final String... names) {
        return List.of(names)
                .stream()
                .map(name -> new Entry(new ServerName(name)))
                .toList();
    }

    @Test
    void namesThatDifferPass() {
        assertThatCode(() -> requireUniqueIgnoringCase(
                serverEntries("stub", "nebius"),
                Entry::name,
                "dealer.servers",
                "server"
        )).doesNotThrowAnyException();
        assertThatCode(() -> requireUniqueIgnoringCase(
                List.<Entry>of(),
                Entry::name,
                "dealer.servers",
                "server"
        )).doesNotThrowAnyException();
    }

    @Test
    void aRepeatedNameIsRefused() {
        assertThatThrownBy(() -> requireUniqueIgnoringCase(
                serverEntries("boards", "stub", "boards"),
                Entry::name,
                "dealer.servers",
                "server"
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "dealer.servers gives boards and boards one name: each server needs its own, "
                                + "even when case is ignored"
                );
    }

    /** Spring Boot binds a list entry without a name as null. */
    @Test
    void anEntryWithoutANameIsRefused() {
        final var entriesWithAGap = List.of(new Entry(new ServerName("stub")), new Entry(null));
        assertThatThrownBy(() -> requireUniqueIgnoringCase(
                entriesWithAGap,
                Entry::name,
                "dealer.servers",
                "server"
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("dealer.servers has an entry without a name");
    }

    @Test
    void namesThatDifferOnlyInCaseAreRefused() {
        final var namesThatAreOneName = List.of(
                List.of("agent-a", "Agent-A"),
                List.of("straße", "STRASSE"),
                List.of("ΟΔΟΣ", "οδοσ")
        );
        namesThatAreOneName.forEach(oneName -> assertThatThrownBy(() -> requireUniqueIgnoringCase(
                        oneName.stream()
                                .map(ClientName::new)
                                .toList(),
                        clientName -> clientName,
                        "dealer.clients",
                        "client"
                ))
                        .hasMessage(
                                "dealer.clients gives %s and %s one name: each client needs its own, "
                                        + "even when case is ignored",
                                oneName.getFirst(),
                                oneName.getLast()
                        ));
    }
}
