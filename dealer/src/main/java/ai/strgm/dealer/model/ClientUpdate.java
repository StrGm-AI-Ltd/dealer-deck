package ai.strgm.dealer.model;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.types.Priority;
import org.jspecify.annotations.Nullable;

/** The changes to a client: a field that's null stays as it is. */
public record ClientUpdate(
        @Nullable Priority priority,
        @Nullable Boolean externalRouting,
        @Nullable ClientState state
) {
}
