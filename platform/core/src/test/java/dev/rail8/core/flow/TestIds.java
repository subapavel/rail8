package dev.rail8.core.flow;

import dev.rail8.core.dlq.Parked;
import dev.rail8.core.record.Snapshot;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Ids for the step maps that tests build in code: each call a new one, of the form of a step id, never one of another call. */
public final class TestIds {

    private static final AtomicInteger LAST = new AtomicInteger();
    /** Each id {@link #named} gave, to the name it was given for. */
    private static final Map<String, String> NAMES = new ConcurrentHashMap<>();

    private TestIds() {}

    /** A new step id: {@code t00001}, {@code t00002} and on, its count in base 36. */
    public static String next() {
        String count = Integer.toString(LAST.incrementAndGet(), 36);
        return "t" + "0".repeat(5 - count.length()) + count;
    }

    /** A new step id, as {@link #next}, that {@link #names} reads back as {@code name}. */
    public static String named(String name) {
        String id = next();
        NAMES.put(id, name);
        return id;
    }

    /**
     * A row's path as a test reads it: {@code ingress} for the arrival's empty path, else each id of {@code path} as the name
     * {@link #named} gave it for, joined by {@code /}. A part that is no such id reads {@code ?<part>}, so a row named by
     * anything but ids never matches a name.
     */
    public static String names(String path) {
        if (path.isEmpty()) return "ingress";
        return Stream.of(path.split("/", -1)).map(id -> NAMES.getOrDefault(id, "?" + id)).collect(Collectors.joining("/"));
    }

    /** {@code row}'s path as {@link #names(String)} reads it. */
    public static String names(Snapshot row) {
        return names(row.stepPath());
    }

    /** {@code parked}'s path as {@link #names(String)} reads it. */
    public static String names(Parked parked) {
        return names(parked.stepPath());
    }
}
