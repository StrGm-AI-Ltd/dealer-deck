package com.strgmai.util;

import java.util.List;
import java.util.Set;

/**
 * Which raw request paths DEALER and DECK let through without a key (#530). A path is matched whole, or by whole
 * segments under a tree, never by a prefix of its text: {@code /actuatorx} isn't under {@code /actuator}. A path that
 * isn't plain is never open, so {@code /actuator/health/../../v1/models} can't pass as health. The error page needs no
 * entry: a filter skips an error dispatch, as the worker's filter notes. The worker opens only its two documents.
 */
public final class RequestPaths {
    /** The trees that anyone may read: health, Swagger UI, springdoc's document and ours. */
    private static final Set<String> OPEN_TREES = Set.of(
            "/actuator/health",
            "/swagger-ui",
            "/v3/api-docs",
            "/openapi"
    );
    /** The single paths that anyone may read: Swagger UI's entry, and springdoc's document as YAML. */
    private static final Set<String> OPEN_PATHS = Set.of(
            "/swagger-ui.html",
            "/v3/api-docs.yaml"
    );
    /**
     * The five parts that make a raw path not plain:
     * <ul>
     * <li>a segment that starts with a dot, {@code /.};</li>
     * <li>a path parameter, {@code ;};</li>
     * <li>an encoded character, {@code %};</li>
     * <li>a backslash;</li>
     * <li>an empty segment, {@code //}.</li>
     * </ul>
     */
    private static final List<String> NOT_PLAIN_PATH_PARTS = List.of("/.", ";", "%", "\\", "//");

    private RequestPaths() {}

    /** Whether anyone may send {@code rawPath} without a key. */
    public static boolean isOpen(final String rawPath) {
        final var openPath = OPEN_PATHS.contains(rawPath)
                || OPEN_TREES.stream()
                        .anyMatch(tree -> isUnder(rawPath, tree));
        return openPath && isPlain(rawPath);
    }

    /** Whether {@code rawPath} is plain, and is {@code tree} itself or a path under it. */
    public static boolean isPlainPathUnder(final String rawPath, final String tree) {
        return isUnder(rawPath, tree) && isPlain(rawPath);
    }

    private static boolean isUnder(final String rawPath, final String tree) {
        return rawPath.equals(tree) || rawPath.startsWith(tree + "/");
    }

    private static boolean isPlain(final String rawPath) {
        return NOT_PLAIN_PATH_PARTS.stream()
                .noneMatch(rawPath::contains);
    }
}
