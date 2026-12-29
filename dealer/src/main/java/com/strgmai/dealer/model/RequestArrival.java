package com.strgmai.dealer.model;

import java.time.Instant;

/**
 * When a request arrived at the scheduler: its place in the arrival order, and the time. A request keeps both when it
 * queues again, so it keeps its place in the queue (#573). It queues again after the request ahead of it in its
 * session is cancelled, or after its lease is lost.
 *
 * @param order orders requests of equal priority by arrival
 * @param at when the request arrived, from which its wait is counted
 */
public record RequestArrival(long order, Instant at) {}
