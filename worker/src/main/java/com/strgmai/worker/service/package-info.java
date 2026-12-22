/**
 * The worker's business logic: its instances, its status and its models' files. The package also holds the ports that
 * the worker uses to reach its processes, its inference servers, its store and its disk. Types are non-null unless
 * they're declared {@code @Nullable} (JSpecify). NullAway checks this rule at compile time.
 */
@NullMarked
package com.strgmai.worker.service;

import org.jspecify.annotations.NullMarked;
