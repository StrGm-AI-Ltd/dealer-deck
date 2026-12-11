package com.strgmai.deck.local.client.model;

import com.strgmai.types.Share;

/** A split model's helper on another worker, which a main instance uses: where it listens on the link, and its share. */
public record WorkerInstanceHelper(String address, Share share) {}
