package dev.rail8.core.flow;

import java.util.concurrent.atomic.AtomicInteger;

/** Ids for the step maps that tests build in code: each call a new one, of the form of a step id, never one of another call. */
public final class TestIds {

    private static final AtomicInteger LAST = new AtomicInteger();

    private TestIds() {}

    /** A new step id: {@code t00001}, {@code t00002} and on, its count in base 36. */
    public static String next() {
        String count = Integer.toString(LAST.incrementAndGet(), 36);
        return "t" + "0".repeat(5 - count.length()) + count;
    }
}
