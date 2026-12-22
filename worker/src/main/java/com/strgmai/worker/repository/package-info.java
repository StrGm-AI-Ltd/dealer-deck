/**
 * What the worker keeps on its disk. A file keeps the worker's instances between runs, behind the service's store port.
 * The model files are behind the model-file port. Types are non-null unless they're declared {@code @Nullable}
 * (JSpecify). NullAway checks this rule at compile time.
 */
@NullMarked
package com.strgmai.worker.repository;

import org.jspecify.annotations.NullMarked;
