package dev.rail8.xslt;

import java.time.Duration;

/**
 * The engine's limits. A step may lower any of them, never raise one. Compiling an expression is bounded by the size of
 * its source and by its time; a run by its fuel, its deadline, the non-tail frames it nests, the bytes it builds, and the time
 * one read or write of its streams blocks ({@link #ioStall()}), measured on the host's clock when the read returns. The
 * engine starts no timer of its own: a read that never returns is ended by the platform's stream.
 */
public final class Limits {

    private static final Limits DEFAULTS = new Limits(64L << 20, 1_000_000_000L, Duration.ofSeconds(10), 5_000,
            256L << 20, Duration.ofSeconds(60), Duration.ofSeconds(60));

    private final long sourceBytes;
    private final long fuel;
    private final Duration deadline;
    private final int frames;
    private final long builtBytes;
    private final Duration ioStall;
    private final Duration compileTime;

    private Limits(long sourceBytes, long fuel, Duration deadline, int frames, long builtBytes, Duration ioStall,
                   Duration compileTime) {
        this.sourceBytes = sourceBytes;
        this.fuel = fuel;
        this.deadline = deadline;
        this.frames = frames;
        this.builtBytes = builtBytes;
        this.ioStall = ioStall;
        this.compileTime = compileTime;
    }

    /** The default limits. */
    public static Limits defaults() { return DEFAULTS; }

    /** The most source a compile reads, in UTF-8 bytes: 64 MiB by default. */
    public long sourceBytes() { return sourceBytes; }

    /** The work a run may do, in units of roughly 10 ns each (a node visited, an item made, a call): 10⁹ by default. */
    public long fuel() { return fuel; }

    /** The time a run may take, not counting the time it is blocked on its streams: 10 s by default. */
    public Duration deadline() { return deadline; }

    /** The non-tail function calls a run may nest: 5 000 by default. */
    public int frames() { return frames; }

    /** The bytes a run may build (sequences, strings, maps, arrays, trees), counted as they are made: 256 MiB by default. */
    public long builtBytes() { return builtBytes; }

    /**
     * The longest one read or write of a run's stream may block: 60 s by default. A read that returns after longer ends
     * the run with LIMIT-IO, as does a stream of the platform's that gives up on a read.
     */
    public Duration ioStall() { return ioStall; }

    /** The time a compile may take: 60 s by default. */
    public Duration compileTime() { return compileTime; }

    /** These limits with at most {@code bytes} of source; it must be from 0 up to the current limit. */
    public Limits sourceBytes(long bytes) {
        return new Limits(lowered(bytes, sourceBytes), fuel, deadline, frames, builtBytes, ioStall, compileTime);
    }

    /** These limits with at most {@code units} of fuel; it must be from 0 up to the current limit. */
    public Limits fuel(long units) {
        return new Limits(sourceBytes, lowered(units, fuel), deadline, frames, builtBytes, ioStall, compileTime);
    }

    /** These limits with a deadline of {@code time}; it must be from 0 up to the current limit. */
    public Limits deadline(Duration time) {
        return new Limits(sourceBytes, fuel, lowered(time, deadline), frames, builtBytes, ioStall, compileTime);
    }

    /** These limits with at most {@code n} non-tail frames; it must be from 0 up to the current limit. */
    public Limits frames(int n) {
        return new Limits(sourceBytes, fuel, deadline, (int) lowered(n, frames), builtBytes, ioStall, compileTime);
    }

    /** These limits with at most {@code bytes} built; it must be from 0 up to the current limit. */
    public Limits builtBytes(long bytes) {
        return new Limits(sourceBytes, fuel, deadline, frames, lowered(bytes, builtBytes), ioStall, compileTime);
    }

    /** These limits with one read or write blocking at most {@code time}; it must be from 0 up to the current limit. */
    public Limits ioStall(Duration time) {
        return new Limits(sourceBytes, fuel, deadline, frames, builtBytes, lowered(time, ioStall), compileTime);
    }

    /** These limits with a compile taking at most {@code time}; it must be from 0 up to the current limit. */
    public Limits compileTime(Duration time) {
        return new Limits(sourceBytes, fuel, deadline, frames, builtBytes, ioStall, lowered(time, compileTime));
    }

    /** The lower of each limit in these and in {@code other}. */
    public Limits lower(Limits other) {
        return new Limits(Math.min(sourceBytes, other.sourceBytes), Math.min(fuel, other.fuel),
                min(deadline, other.deadline), Math.min(frames, other.frames), Math.min(builtBytes, other.builtBytes),
                min(ioStall, other.ioStall), min(compileTime, other.compileTime));
    }

    private static long lowered(long value, long current) {
        if (value < 0 || value > current) {
            throw new IllegalArgumentException("a limit can only be lowered: " + value + " > " + current);
        }
        return value;
    }

    private static Duration lowered(Duration value, Duration current) {
        if (value.isNegative() || value.compareTo(current) > 0) {
            throw new IllegalArgumentException("a limit can only be lowered: " + value + " > " + current);
        }
        return value;
    }

    private static Duration min(Duration a, Duration b) { return a.compareTo(b) <= 0 ? a : b; }
}
