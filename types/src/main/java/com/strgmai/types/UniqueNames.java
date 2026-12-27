package com.strgmai.types;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Checks that each name in a configuration list is its own. The domain model makes names unique when case is ignored
 * (D306). Code that keys a list's entries by name would otherwise keep only one of two entries with the same name.
 */
public final class UniqueNames {
    private UniqueNames() {
    }

    /**
     * Throws when two of {@code entries} have names with one case-folded form. The message starts with
     * {@code listKey}, such as {@code dealer.servers}, and names the repeated name. It calls each entry a
     * {@code entryKind}, such as "server". A list entry without a name binds its name as null, so that throws too, with
     * a message that names the list.
     */
    public static <E, N extends CaseInsensitiveName<N>> void requireUniqueIgnoringCase(
            final List<E> entries,
            final Function<E, ? extends @Nullable N> nameOf,
            final String listKey,
            final String entryKind
    ) {
        final var names = entries.stream()
                .map(nameOf)
                .toList();
        if (names.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(listKey + " has an entry without a name");
        }
        final var namesByCaseFoldedName = names.stream()
                .map(Objects::requireNonNull)
                .collect(groupingBy(CaseInsensitiveName::caseFolded, LinkedHashMap::new, toList()));
        namesByCaseFoldedName.values().stream()
                .filter(namesOfEntriesWithOneName -> namesOfEntriesWithOneName.size() > 1)
                .findFirst()
                .ifPresent(namesOfEntriesWithOneName -> {
                    final var repeatedNames = namesOfEntriesWithOneName.stream()
                            .map(Object::toString)
                            .collect(joining(" and "));
                    throw new IllegalArgumentException(
                            "%s gives %s one name: each %s needs its own, even when case is ignored"
                                    .formatted(listKey, repeatedNames, entryKind)
                    );
                });
    }
}
