package dev.rail8.xslt.xml;

/** Called at every refill of a scanner's window, so at least once per 64 KiB read; throws to cancel the parse. */
public interface Checkpoint {

    void check();
}
