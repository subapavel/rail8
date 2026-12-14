package dev.rail8.xslt.xml;

/** What a parse reads. */
public enum Shape {
    /** A document entity. */
    DOCUMENT,
    /**
     * An external general parsed entity, as {@code parse-xml-fragment} reads one: an optional text declaration, then content;
     * no DOCTYPE; text at the top level is allowed and kept.
     */
    FRAGMENT,
    /** A document whose nodes carry their line and column: a stylesheet module. */
    MODULE
}
