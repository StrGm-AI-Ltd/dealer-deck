package com.strgmai.dealer.model;

import com.strgmai.types.ModelName;
import java.util.List;

/**
 * A virtual {@code auto-*} model: its name, and the smallest context window that a profile needs to serve the model.
 */
public record AutoTier(ModelName modelName, int contextWindow) {
    /** The tiers that DEALER lists in {@code /v1/models}, smallest first. */
    public static final List<AutoTier> ALL = List.of(
            new AutoTier(new ModelName("auto-32k"), 32_768), new AutoTier(new ModelName("auto-65k"), 65_536),
            new AutoTier(new ModelName("auto-128k"), 131_072));
}
