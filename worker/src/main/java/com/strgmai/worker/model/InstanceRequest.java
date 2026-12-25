package com.strgmai.worker.model;

import static com.strgmai.worker.api.model.InstanceRole.HELPER;

import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What DECK asks a worker to start. Starting an instance again with an equal request changes nothing.
 *
 * @param contextWindow the most tokens that a main instance holds; a helper has none
 * @param share the fraction of the model's layers that DECK plans for this part; llama.cpp's own fit decides the real
 *        fraction (D398)
 * @param helpers a split model's helpers, for its main instance
 */
public record InstanceRequest(
        InstanceRole role,
        WorkerModelName model,
        @Nullable Integer contextWindow,
        double share,
        List<HelperRef> helpers
) {
    /** Whether this request starts a part of a split: a helper, or a main instance with helpers (D429). */
    public boolean isPartOfASplit() {
        return role == HELPER || !helpers.isEmpty();
    }
}
