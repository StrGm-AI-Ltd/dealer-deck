/**
 * The LOCAL server: placing instances on its workers, starting and stopping them, and reconciling with the boards. It
 * reaches the boards through its ports, {@link com.strgmai.deck.local.service.WorkerPrograms} and
 * {@link com.strgmai.deck.local.service.InferenceServerChats}, whose adapters are in the client package.
 * <p>
 * It starts its background work through a third port, {@link com.strgmai.deck.local.service.LifecycleThreads}, so a
 * test can keep track of the threads. That port's implementation stays here, in the core, because it uses only the
 * JDK's threads.
 */
@NullMarked
package com.strgmai.deck.local.service;

import org.jspecify.annotations.NullMarked;
