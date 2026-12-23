package com.strgmai.util;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which raw request paths DEALER and DECK let through without a key (#530). A path is matched whole, or by whole
 * segments under a tree, never by a prefix of its text: {@code /actuatorx} isn't under {@code /actuator}. Some paths
 * are never open: those with a dot segment, a path parameter, an encoded character, a backslash or an empty segment.
 * So {@code /actuator/health/../../v1/models} can't pass as health. The worker matches its documents the same way.
 */
public final class RequestPaths {
    /** The trees that anyone may read: health, the API documents and Swagger UI. */
    private static final List<String> OPEN_TREES = List.of(
            "/actuator/health",
            "/swagger-ui",
            "/v3/api-docs",
            "/openapi"
    );
    /** The single paths that anyone may read: Swagger UI's entry, the error page and the browser's icon. */
    private static final Set<String> OPEN_PATHS = Set.of(
            "/swagger-ui.html",
            "/error",
            "/favicon.ico"
    );
    /** What a raw path may hold that could make it look like another: {@code .}, {@code ;}, {@code %}, {@code \}. */
    private static final Pattern DRESSED_UP = Pattern.compile("/\\.|;|%|\\\\|//");

    private RequestPaths() {}

    /** Whether anyone may send {@code rawPath} without a key. */
    public static boolean isOpen(final String rawPath) {
        return OPEN_PATHS.contains(rawPath)
                || OPEN_TREES.stream().anyMatch(tree -> isIn(rawPath, tree));
    }

    /** Whether {@code rawPath} is {@code tree} itself, or a path under it, and isn't dressed up as one. */
    public static boolean isIn(final String rawPath, final String tree) {
        final var inTree = rawPath.equals(tree) || rawPath.startsWith(tree + "/");
        return inTree && !DRESSED_UP.matcher(rawPath).find();
    }
}
