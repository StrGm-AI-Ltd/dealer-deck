package com.strgmai.worker.controller;

import static java.util.Objects.requireNonNullElse;

import com.strgmai.worker.api.model.InstanceHelper;
import com.strgmai.worker.api.model.InstanceStart;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What worker.yaml requires of a start request. The worker checks the rules by hand: a bean validator would load
 * hundreds of classes into a board's memory for these few fields. A field that breaks a rule is a 400 that names the
 * field.
 */
final class InstanceStartChecks {
    private InstanceStartChecks() {}

    /** {@code instanceStart}, once it meets worker.yaml's rules; throws for the first field that breaks a rule. */
    static InstanceStart checked(final InstanceStart instanceStart) {
        require(instanceStart.getRole() != null, "role", "is required");
        require(instanceStart.getModel() != null, "model", "is required");
        final var contextWindow = instanceStart.getContextWindow();
        require(contextWindow == null || contextWindow >= 1, "contextWindow", "must be at least 1");
        requireShare(instanceStart.getShare(), "share");
        final List<InstanceHelper> helpers = requireNonNullElse(
                instanceStart.getHelpers(),
                List.of()
        );
        helpers.forEach(helper -> {
            require(helper.getAddress() != null, "helpers", "each needs an address");
            requireShare(helper.getShare(), "helpers");
        });
        return instanceStart;
    }

    /** A share, if given, is above 0 and at most 1. */
    private static void requireShare(final @Nullable Double share, final String param) {
        require(
                share == null || (share > 0 && share <= 1),
                param,
                "a share must be above 0 and at most 1"
        );
    }

    private static void require(final boolean rule, final String param, final String reason) {
        if (!rule) {
            throw new InvalidInstanceStartException(
                    "Invalid request body: %s %s".formatted(param, reason),
                    param
            );
        }
    }
}
