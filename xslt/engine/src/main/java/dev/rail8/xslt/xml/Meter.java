package dev.rail8.xslt.xml;

/**
 * Counts the bytes a parse retains. {@link #charge} is called before the memory it counts is allocated and throws the
 * meter's own error when the meter's finite budget would be passed; {@link #release} gives bytes back.
 */
public interface Meter {

    void charge(long bytes);

    void release(long bytes);
}
