package com.sanctions.matching.analysis;

/**
 * What part a token plays in a name, which decides how much it counts when two names are aligned.
 */
public enum TokenRole {
    /** A distinctive word of the name: first name, family name, or an organisation's own name. */
    CORE(1.0),
    /** A generic business word in an organisation name (Trading, Pharma, International). */
    DESCRIPTOR(0.5),
    /** A person's middle name or patronymic, which is often omitted. */
    MIDDLE(0.25),
    /** A single-letter initial. */
    INITIAL(0.25),
    /** A connecting word (bin, de, van, of). */
    PARTICLE(0.15),
    /** A title (Dr, Sheikh, Jr). Ignored. */
    HONORIFIC(0.0),
    /** A corporate legal form (Inc, Ltd, GmbH, OOO). Ignored. */
    LEGAL_FORM(0.0);

    private final double weight;

    TokenRole(double weight) {
        this.weight = weight;
    }

    public double weight() {
        return weight;
    }

    /** Roles that can drive Stage 1 recall. Low-information roles never do. */
    public boolean isSearchable() {
        return this == CORE || this == DESCRIPTOR || this == MIDDLE;
    }
}
