package dev.rail8.xslt.xpath;

/** The thirteen axes of XPath 3.1. */
public enum Axis {
    CHILD("child", false),
    DESCENDANT("descendant", false),
    ATTRIBUTE("attribute", false),
    SELF("self", false),
    DESCENDANT_OR_SELF("descendant-or-self", false),
    FOLLOWING_SIBLING("following-sibling", false),
    FOLLOWING("following", false),
    NAMESPACE("namespace", false),
    PARENT("parent", true),
    ANCESTOR("ancestor", true),
    PRECEDING_SIBLING("preceding-sibling", true),
    PRECEDING("preceding", true),
    ANCESTOR_OR_SELF("ancestor-or-self", true);

    private final String spelling;
    private final boolean reverse;

    Axis(String spelling, boolean reverse) {
        this.spelling = spelling;
        this.reverse = reverse;
    }

    /** The axis's name as written before {@code ::}. */
    public String spelling() { return spelling; }

    /** Whether it reads in reverse document order. */
    public boolean isReverse() { return reverse; }

    /** The axis named {@code name}, or null. */
    static Axis named(String name) {
        for (Axis a : values()) if (a.spelling.equals(name)) return a;
        return null;
    }
}
