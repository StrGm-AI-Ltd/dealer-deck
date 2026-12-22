/**
 * The program on each worker that runs inference servers when its DECK server asks. A BC-250 board is one example of a
 * worker. Types are non-null unless they're declared {@code @Nullable} (JSpecify). NullAway checks this rule at compile
 * time.
 */
@NullMarked
package com.strgmai.worker;

import org.jspecify.annotations.NullMarked;
