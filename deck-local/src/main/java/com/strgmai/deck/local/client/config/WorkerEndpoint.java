package com.strgmai.deck.local.client.config;

/** A worker's program: its base URL, and the worker's own key, which only its DECK server has. */
// TODO(#537): the worker's key gets a type of its own
public record WorkerEndpoint(String baseUrl, String workerKey) {
    /** Its base URL alone: the key never reaches a log. */
    @Override
    public String toString() {
        return baseUrl;
    }
}
