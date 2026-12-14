package dev.rail8.xslt.xdm;

/** How many items a sequence type allows: none, exactly one, at most one, any number, or at least one. */
public enum Occurrence {
    /** {@code empty-sequence()}. */
    ZERO(""),
    ONE(""),
    ZERO_OR_ONE("?"),
    ZERO_OR_MORE("*"),
    ONE_OR_MORE("+");

    private final String indicator;

    Occurrence(String indicator) { this.indicator = indicator; }

    /** The occurrence indicator, empty for one. */
    public String indicator() { return indicator; }

    public boolean allowsZero() { return this == ZERO || this == ZERO_OR_ONE || this == ZERO_OR_MORE; }

    public boolean allowsMany() { return this == ZERO_OR_MORE || this == ONE_OR_MORE; }

    /** Whether {@code n} items are allowed. */
    public boolean allows(long n) {
        if (n == 0) return allowsZero();
        if (this == ZERO) return false;
        return n == 1 || allowsMany();
    }

    /** Whether every count this occurrence allows, {@code other} allows too. */
    public boolean within(Occurrence other) {
        return (!allowsZero() || other.allowsZero()) && (!allowsMany() || other.allowsMany()) && (this == ZERO || other != ZERO);
    }
}
