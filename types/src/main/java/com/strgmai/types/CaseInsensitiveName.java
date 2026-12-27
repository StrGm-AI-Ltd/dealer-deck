package com.strgmai.types;

import java.util.Locale;

/**
 * A name that the domain model compares with case ignored (D306). Two names are one name when their case-folded forms
 * are equal.
 *
 * @param <N> the name's own type
 */
public interface CaseInsensitiveName<N extends CaseInsensitiveName<N>> {
    /** This name with its case folded, by {@link #caseFolded(String)}. */
    N caseFolded();

    /**
     * {@code text} in upper case, then in lower case, for the root locale. Lower case alone gives two forms to names
     * such as {@code straße} and {@code STRASSE}, or {@code ΟΔΟΣ} and {@code οδοσ}; this gives one.
     */
    static String caseFolded(final String text) {
        return text.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }
}
