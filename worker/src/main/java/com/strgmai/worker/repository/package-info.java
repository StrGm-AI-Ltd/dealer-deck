/** What the worker keeps on its disk: its instances between runs, a file behind the service's store port, and the model files behind the model-file port. Types are non-null unless declared {@code @Nullable} (JSpecify), and NullAway checks it at compile time. */
@NullMarked
package com.strgmai.worker.repository;

import org.jspecify.annotations.NullMarked;
