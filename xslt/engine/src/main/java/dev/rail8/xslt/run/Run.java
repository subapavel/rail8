package dev.rail8.xslt.run;

import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.tree.Ids;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xml.Checkpoint;

import java.time.InstantSource;
import dev.rail8.xslt.xdm.Sequence;

import java.util.IdentityHashMap;

/**
 * The accounts of one run, used on the run's one thread: fuel, the deadline, the frames in use, the bytes built and the
 * interrupt. One unit of fuel stands for roughly 10 ns of work: a node visited, an item produced, an operator applied, a
 * call made. Every {@link #CHECK_EVERY} units, and at every {@link #check()}, it reads the clock and the thread's interrupt
 * flag; so an interrupt ends a run within that much work, as {@code CANCELLED}, and the flag stays set.
 *
 * <p>The deadline counts the time the run does not spend blocked on its input or output streams: those report the time
 * they were blocked through {@link #blocked(long)}. Built bytes are what the run made that it may hold (sequences,
 * strings, maps, arrays, trees), counted as they are made and never given back.
 *
 * <p>It is the meter of the regex package (fuel, deadline, interrupt) and the XML parser's checkpoint; {@link #xmlMeter()}
 * is the parser's meter, which counts what a parse retains as built.
 */
public final class Run implements dev.rail8.xslt.regex.Meter, Checkpoint {

    /** The fuel spent between two readings of the clock and the interrupt flag. */
    public static final long CHECK_EVERY = 1L << 16;

    private final InstantSource clock;
    private final long fuelLimit;
    private final long timeLimitNanos;
    private final int maxFrames;
    private final long maxBuilt;
    private final long ioStallNanos;
    private final java.time.Instant started;
    private final long startNanos;
    private final Regexes regexes;

    private long fuel;
    private long untilCheck = CHECK_EVERY;
    private long blockedNanos;
    private int frames;
    private long built;
    private RegexRun regexRun;
    /** What each regex call site keeps for this run: the last pattern it compiled. */
    private IdentityHashMap<Object, Object> sites;
    private IdentityHashMap<Tree, Integer> documents;
    private java.util.Set<Tree> indexed;
    private java.util.Set<Tree> shared;
    private java.util.HashMap<Object, Sequence> remembered;

    /** The most function results a run remembers; past it, calls are evaluated anew. */
    static final int MAX_REMEMBERED = 1 << 16;

    /**
     * A run that starts now on {@code clock}: at most {@code fuel} units of fuel, {@code timeLimitNanos} of time not
     * blocked on its streams, {@code maxFrames} non-tail frames, {@code maxBuilt} bytes built, and {@code ioStallNanos}
     * blocked in one read of a stream; the patterns it computes are compiled into, and served from, {@code regexes}.
     */
    public Run(InstantSource clock, long fuel, long timeLimitNanos, int maxFrames, long maxBuilt, long ioStallNanos,
               Regexes regexes) {
        this.clock = clock;
        this.fuelLimit = fuel;
        this.fuel = fuel;
        this.timeLimitNanos = timeLimitNanos;
        this.maxFrames = maxFrames;
        this.maxBuilt = maxBuilt;
        this.ioStallNanos = ioStallNanos;
        this.regexes = regexes;
        this.started = clock.instant();
        this.startNanos = nanos(started);
    }

    private long nanos() { return nanos(clock.instant()); }

    private static long nanos(java.time.Instant t) { return t.getEpochSecond() * 1_000_000_000L + t.getNano(); }

    /** The clock's reading when the run started: the one instant the run reads as the current dateTime. */
    public java.time.Instant started() { return started; }

    /** Charges {@code units} of fuel: LIMIT-FUEL when it is spent; every so often the deadline and the interrupt too. */
    @Override
    public void charge(long units) {
        fuel -= units;
        if (fuel < 0) {
            fuel = -1;
            throw new Limit("LIMIT-FUEL", "the run used more than " + fuelLimit + " units of fuel");
        }
        untilCheck -= units;
        if (untilCheck <= 0 || units == 0) check();
    }

    /** The namespace nodes of element {@code e}, in document order; each declaration visited is one unit of fuel. */
    public dev.rail8.xslt.xdm.SequenceIterator namespaceNodes(dev.rail8.xslt.xdm.NodeItem e) {
        return Nav.axis(dev.rail8.xslt.xpath.Axis.NAMESPACE, e,
                Match.of(new dev.rail8.xslt.xdm.ItemType.AnyNode(), dev.rail8.xslt.xpath.Axis.NAMESPACE, null), this);
    }

    /** One unit of fuel. */
    public void tick() {
        if (--fuel < 0) charge(0);
        if (--untilCheck <= 0) check();
    }

    /** CANCELLED when the thread is interrupted; LIMIT-TIME when the deadline has passed. */
    @Override
    public void check() {
        untilCheck = CHECK_EVERY;
        if (fuel < 0) {
            throw new Limit("LIMIT-FUEL", "the run used more than " + fuelLimit + " units of fuel");
        }
        if (Thread.currentThread().isInterrupted()) throw new Limit("CANCELLED", "the run was cancelled");
        if (nanos() - startNanos - blockedNanos > timeLimitNanos) {
            throw new Limit("LIMIT-TIME", "the run took longer than " + timeLimitNanos / 1_000_000 + " ms");
        }
    }

    /**
     * Takes {@code nanos} the run spent blocked in one read or write of its streams off its time: LIMIT-IO when that one
     * read or write blocked longer than its limit.
     */
    public void blocked(long nanos) {
        blockedNanos += nanos;
        if (nanos > ioStallNanos) {
            throw new Limit("LIMIT-IO", "a read or write blocked longer than " + ioStallNanos / 1_000_000 + " ms");
        }
    }

    /** The clock's reading now, in nanoseconds; for a stream that measures how long it was blocked. */
    public long now() { return nanos(); }

    /** The fuel left. */
    public long fuelLeft() { return Math.max(fuel, 0); }

    /** The fuel spent so far. */
    public long fuelSpent() { return fuelLimit - Math.max(fuel, 0); }

    /** The run's deadline on its clock, in nanoseconds since the epoch, not counting time blocked on streams so far. */
    public long deadline() { return startNanos + blockedNanos + timeLimitNanos; }

    /** The time the run may take, in nanoseconds. */
    public long timeLimit() { return timeLimitNanos; }

    /** Counts {@code bytes} built: LIMIT-BUILT when the run has built more than its limit. */
    public void chargeBuilt(long bytes) {
        built += bytes;
        if (built > maxBuilt) {
            built = maxBuilt + 1;
            throw new Limit("LIMIT-BUILT", "the run built more than " + maxBuilt + " bytes");
        }
    }

    /** The bytes built so far. */
    public long built() { return built; }

    /**
     * The number of {@code t} in this run, from 1, in the order the run first asks: what {@code fn:generate-id} names a
     * document by, so that the same run gives the same names.
     */
    int document(Tree t) {
        if (documents == null) documents = new IdentityHashMap<>();
        Integer n = documents.get(t);
        if (n == null) {
            chargeBuilt(48);
            documents.put(t, n = documents.size() + 1);
        }
        return n;
    }

    /** The result remembered for {@code key}, or null. */
    Sequence remembered(Object key) { return remembered == null ? null : remembered.get(key); }

    /** Remembers {@code value} for {@code key}, its {@code bytes} built, unless the run already remembers its most. */
    void remember(Object key, Sequence value, long bytes) {
        if (remembered == null) remembered = new java.util.HashMap<>();
        if (remembered.size() >= MAX_REMEMBERED) return;
        chargeBuilt(bytes);
        remembered.put(key, value);
    }

    /** The index of the IDs of {@code t}: its bytes and one unit of fuel per attribute charged on the run's first use. */
    Ids ids(Tree t) {
        if (indexed == null) indexed = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Ids i = t.ids();
        if (indexed.add(t)) {
            charge(t.attributes);
            chargeBuilt(i.bytes());
        }
        return i;
    }

    /** Marks {@code t} as a tree other runs read too: an index of it that depends on nothing of a run may be kept with it. */
    public void share(Tree t) {
        if (shared == null) shared = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        shared.add(t);
    }

    /** Whether other runs read {@code t} too. */
    public boolean shares(Tree t) { return shared != null && shared.contains(t); }

    /** The XML parser's meter: what a parse retains is built, and what it gives back stays counted. */
    public dev.rail8.xslt.xml.Meter xmlMeter() {
        return new dev.rail8.xslt.xml.Meter() {
            @Override public void charge(long bytes) { chargeBuilt(bytes); }

            @Override public void release(long bytes) { }
        };
    }

    /** Enters a non-tail frame: LIMIT-FRAMES past the limit. */
    public void enter() {
        if (++frames > maxFrames) {
            frames--;
            throw new Limit("LIMIT-FRAMES", "the run nested more than " + maxFrames + " calls");
        }
    }

    /** Leaves a frame entered with {@link #enter()}. */
    public void leave() { frames--; }

    /** The frames in use. */
    public int frames() { return frames; }

    /** The run's regex state, made on first use. */
    public RegexRun regexRun() {
        if (regexRun == null) regexRun = new RegexRun(regexes.limits(), this);
        return regexRun;
    }

    /** The regexes the patterns this run computes are compiled into and served from. */
    public Regexes regexes() { return regexes; }

    /** What call site {@code site} keeps for this run; null before it kept anything. */
    Object site(Object site) { return sites == null ? null : sites.get(site); }

    /** Keeps {@code value} for call site {@code site} in this run, in place of what it kept. */
    void site(Object site, Object value) {
        if (sites == null) sites = new IdentityHashMap<>();
        sites.put(site, value);
    }
}
