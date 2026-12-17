package com.strgmai.deck.local.model;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.Share;

/** A split model's helper on another worker, which its main part uses: where it listens on the link, and its share. */
public record HelperServer(InferenceServerAddress address, Share share) {}
