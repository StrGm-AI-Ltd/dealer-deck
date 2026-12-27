package com.strgmai.util;

import static com.strgmai.util.UniqueNames.requireUniqueIgnoringCase;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A configuration list's names are each its own, even when case is ignored (D306). */
class UniqueNamesTest {
    private static final UnaryOperator<String> LOWER_CASE = name -> name.toLowerCase(Locale.ROOT);

    @Test
    void namesThatDifferPass() {
        assertThatCode(() -> requireUniqueIgnoringCase(
                List.of("stub", "nebius"),
                LOWER_CASE,
                "dealer.servers",
                "server"
        )).doesNotThrowAnyException();
        assertThatCode(() -> requireUniqueIgnoringCase(
                List.of(),
                LOWER_CASE,
                "dealer.servers",
                "server"
        )).doesNotThrowAnyException();
    }

    @Test
    void aRepeatedNameIsRefused() {
        assertThatThrownBy(() -> requireUniqueIgnoringCase(
                List.of("boards", "stub", "boards"),
                LOWER_CASE,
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
        final List<@Nullable String> namesWithAGap = Arrays.asList("stub", null);
        assertThatThrownBy(() -> requireUniqueIgnoringCase(
                namesWithAGap,
                name -> name,
                "dealer.servers",
                "server"
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("dealer.servers has an entry without a name");
    }

    @Test
    void namesThatDifferOnlyInCaseAreRefused() {
        assertThatThrownBy(() -> requireUniqueIgnoringCase(
                List.of("agent-a", "Agent-A"),
                LOWER_CASE,
                "dealer.clients",
                "client"
        ))
                .hasMessage(
                        "dealer.clients gives agent-a and Agent-A one name: each client needs its own, "
                                + "even when case is ignored"
                );
    }
}
