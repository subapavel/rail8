package dev.rail8.xslt.regex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * A compiled pattern. Immutable to its callers and shared by every run and thread; whatever a call needs as scratch
 * memory is in its {@link RegexRun}.
 *
 * <p>A pattern is <em>linear</em> when it has no back-reference and its expanded size fits; it is <em>plain</em> when,
 * besides, no unbounded loop stands over a body that can match the zero-length string. A plain pattern runs on the VM
 * within a work allowance and then on its automata or the linear matcher; a linear pattern that is not plain runs on its
 * automata or the linear matcher; any other pattern runs on the VM under the step bound. Every route gives the same
 * answer.
 */
public final class Regex {

    static final int PLAIN = 0;
    static final int LINEAR = 1;
    static final int NONLINEAR = 2;

    /** The compare-and-set of {@link #building}, made as the class is initialized. */
    private static final AtomicIntegerFieldUpdater<Regex> BUILDING =
            AtomicIntegerFieldUpdater.newUpdater(Regex.class, "building");

    /** The parts a pattern builds after its compile, as {@link Regexes#publish} names them. */
    static final int REQUIRED = 0;
    static final int EXPANDED = 1;
    static final int AUTOMATA = 2;

    /** The uses of a computed pattern at which its automata are built. */
    static final int BUILD_AT = 256;

    final Dialect dialect;
    /** The key of a computed pattern: its flags and text, and their keyed hash; the hash is 0 for a literal pattern. */
    final String flags;
    final String pattern;
    final long hash;
    final boolean xsd;
    final int groupCount;
    final boolean matchesEmpty;
    final List<String> warnings;
    /** The group each capturing group stands in, by number; 0 for one at the top. */
    private final int[] parents;
    final int kind;
    final Code code;
    final RegexLimits limits;
    final Regexes owner;
    final boolean literal;
    private final Node tree;
    /** The tree the automata are built from, without a leading {@code ^} and a trailing {@code $}; null without automata. */
    final Node dfaTree;
    final boolean startAnchored;
    final boolean endAnchored;
    /**
     * The unit below 128 every match begins with, when the forward automaton searches; -1 when there is none. The
     * automaton's state stays its start over every unit before it, so a search goes straight to it.
     */
    private final int leadUnit;
    /** Whether a match holds {@link #leadUnit} at its start alone, so its start is the last one before its end. */
    private final boolean leadOnce;
    private final long baseBytes;
    /** The work counted by the compile: the parse and the program, never an automaton. */
    final long compileWork;
    /** The literal every match contains, found on the first call that searches it; null until then. */
    private volatile Literal required;

    private volatile Expanded expanded;
    volatile Automata automata;
    /**
     * The claim on the build of a computed pattern's automata: a build runs inside its monitor, and a call that needs
     * automata under build waits to enter it. Null for a literal pattern.
     */
    private final Object claim;
    /** 1 while a call holds or is about to take the build; read only to keep calls that need no automata from waiting. */
    private volatile int building;
    /** The uses of a computed pattern; a plain field, a lost update only delays the build. */
    private int uses;
    /** The automata builds, and the calls that found a build under way when they needed automata, for the tests. */
    final AtomicInteger builds = new AtomicInteger();
    final AtomicInteger waits = new AtomicInteger();

    // the cache's bookkeeping, written inside the monitor of the owner
    /** The next older pattern of the same chain; read by lookups with no lock. */
    volatile Regex next;
    /** The pattern that arrived after it, on the list. */
    Regex newer;
    /** Its number in the order of arrival; -1 until it is cached. */
    long arrival = -1;
    /** The bytes the cache counts for it. */
    long counted;

    /** The two automata of a pattern; either may be missing when a bound stopped its build. */
    record Automata(Dfa forward, Dfa reverse, long bytes) {}

    private Regex(Dialect dialect, String flags, String pattern, long hash, int groupCount, List<String> warnings, int kind, Node tree, Node dfaTree,
                  boolean startAnchored, boolean endAnchored, Code code, Expanded expanded, RegexLimits limits,
                  Regexes owner, boolean literal, long compileWork) {
        this.dialect = dialect;
        this.flags = flags;
        this.pattern = pattern;
        this.hash = hash;
        this.claim = literal ? null : new Object();
        this.xsd = dialect != Dialect.XPATH;
        this.groupCount = groupCount;
        this.matchesEmpty = tree.matchesEmpty();
        this.warnings = warnings;
        this.parents = new int[groupCount + 1];
        // a group stands in another only when there are two or more
        if (groupCount > 1) parents(tree, 0, parents);
        this.kind = kind;
        this.tree = tree;
        this.dfaTree = dfaTree;
        this.startAnchored = startAnchored;
        this.endAnchored = endAnchored;
        this.code = code;
        this.leadUnit = code != null && code.prefix.length > 0 && code.prefix[0] < 0x80 && !xsd && !startAnchored
                ? code.prefix[0] : -1;
        this.leadOnce = leadUnit >= 0 && code.leadOnce();
        this.expanded = expanded;
        this.limits = limits;
        this.owner = owner;
        this.literal = literal;
        this.compileWork = compileWork;
        this.baseBytes = 128 + 4L * (groupCount + 1) + treeBytes(tree) + (code == null ? 0 : code.bytes()) + (expanded == null ? 0 : expanded.bytes());
    }

    static Regex compile(String pattern, String flags, Dialect dialect, Regexes owner, boolean literal, Ctx ctx)
            throws RegexError {
        return compile(pattern, flags, dialect, 0, owner, literal, ctx);
    }

    /** A pattern whose key hashes to {@code hash} under its owner's process key. */
    static Regex compile(String pattern, String flags, Dialect dialect, long hash, Regexes owner, boolean literal, Ctx ctx)
            throws RegexError {
        int f = Parser.flags(flags, dialect);
        List<String> warnings = new ArrayList<>();
        int[] groups = new int[1];
        Node tree = Parser.parse(pattern, dialect, f, ctx, warnings, groups);
        long size = Code.size(tree) + 1;
        long slots = 2L * groups[0] + 2;
        boolean linear = !Code.hasBackref(tree) && size <= Code.EXPAND_LIMIT && size * slots <= Code.LINEAR_CELLS;
        boolean plain = linear && !Code.emptyLoop(tree);
        int kind = plain ? PLAIN : linear ? LINEAR : NONLINEAR;
        boolean xsd = dialect != Dialect.XPATH;
        Code code = kind == LINEAR ? null : Code.compile(tree, groups[0], size, xsd, ctx);
        Expanded expanded = kind == LINEAR ? Expanded.of(tree, true, false, new Code.SetTable(), ctx.work) : null;
        Node stripped = tree;
        boolean sa = false;
        boolean ea = false;
        if (!xsd) {
            if (tree.kind == Node.BOL) {
                sa = true;
                stripped = Node.cat();
            } else if (tree.kind == Node.EOL) {
                ea = true;
                stripped = Node.cat();
            } else if (tree.kind == Node.CAT && tree.kids.length > 0) {
                int from = 0;
                int to = tree.kids.length;
                if (tree.kids[0].kind == Node.BOL) {
                    sa = true;
                    from = 1;
                }
                if (to > from && tree.kids[to - 1].kind == Node.EOL) {
                    ea = true;
                    to--;
                }
                stripped = Node.cat(Arrays.copyOfRange(tree.kids, from, to));
            }
        }
        boolean eligible = linear && (f & Parser.M) == 0 && !Code.hasAssertion(stripped);
        return new Regex(dialect, flags, pattern, hash, groups[0], dialect == Dialect.XSD11 ? List.copyOf(warnings) : List.of(), kind, tree,
                eligible ? stripped : null, sa, ea, code, expanded, ctx.limits, owner, literal, ctx.work.total);
    }

    private static void parents(Node n, int in, int[] out) {
        int inner = in;
        if (n.kind == Node.GROUP && n.value > 0) {
            out[n.value] = in;
            inner = n.value;
        }
        if (n.kids != null) for (Node k : n.kids) parents(k, inner, out);
    }

    private static long treeBytes(Node n) {
        long b = 40;
        if (n.set != null) b += 16 + 4L * n.set.length;
        if (n.kids != null) for (Node k : n.kids) b += 8 + treeBytes(k);
        return b;
    }

    /** The bytes this pattern retains, automata included. */
    long bytes() {
        Automata a = automata;
        return baseBytes + (a == null ? 0 : a.bytes());
    }

    /** Capturing groups; 0 in the XSD dialects. */
    public int groupCount() { return groupCount; }

    /** The capturing group that group {@code group} (1 to groupCount()) stands in; 0 when it stands in none. */
    public int groupParent(int group) { return parents[group]; }

    /** What {@code matches} answers for the zero-length subject. */
    public boolean matchesEmpty() { return matchesEmpty; }

    /** XSD11 only: the block names that were not recognized. */
    public List<String> warnings() { return warnings; }

    /** The fuel every {@code Regexes.computed} call that returns a linear pattern pays for its preparation. */
    static final long SHARE = 128;
    /** The work a {@code matches} call, a {@code scan} and a {@code next()} are charged on a linear pattern besides units. */
    static final int MATCHES = 64;
    static final int SCAN = 64;
    static final long NEXT = 16;

    /**
     * The fuel every call of {@code Regexes.computed} that returns this pattern is charged: its parse and its program as
     * the compile counts them, and for a linear pattern a fixed share of 128 that pays for its preparation (its automata
     * and its expanded program) in advance, whether it is ever prepared or not. The same for an equal pattern, flags,
     * dialect and limits.
     */
    public long compileFuel() { return (compileWork + 7) / 8 + (kind == NONLINEAR ? 0 : SHARE); }

    /** XPATH: true when some substring matches. XSD10, XSD11: true when the whole subject matches. */
    public boolean matches(byte[] utf8, int off, int len, boolean ascii, RegexRun run) {
        run.subject(utf8, off, len, ascii);
        try {
            return matchesNow(run);
        } finally {
            run.work.settle();
        }
    }

    /** XPATH: true when some substring matches. XSD10, XSD11: true when the whole subject matches. */
    public boolean matches(String subject, RegexRun run) {
        run.subject(subject);
        try {
            return matchesNow(run);
        } finally {
            run.work.settle();
        }
    }

    /** The matches of the pattern in the subject, from left to right. Dialect XPATH only. */
    public Scan scan(byte[] utf8, int off, int len, boolean ascii, boolean groups, RegexRun run) {
        if (xsd) throw new IllegalStateException("scan is for the XPATH dialect");
        run.subject(utf8, off, len, ascii);
        try {
            noteUse(run, len);
            if (kind != NONLINEAR) run.work.add(SCAN);
        } finally {
            run.work.settle();
        }
        return new Scan(this, run, utf8, null, off, off + len, ascii, groups, kind != NONLINEAR ? SCAN : 0);
    }

    /** The matches of the pattern in the subject, from left to right. Dialect XPATH only. */
    public Scan scan(String subject, boolean groups, RegexRun run) {
        if (xsd) throw new IllegalStateException("scan is for the XPATH dialect");
        run.subject(subject);
        try {
            noteUse(run, subject.length());
            if (kind != NONLINEAR) run.work.add(SCAN);
        } finally {
            run.work.settle();
        }
        return new Scan(this, run, null, subject, 0, subject.length(), false, groups, kind != NONLINEAR ? SCAN : 0);
    }

    // ------------------------------------------------------------------ the route of a call
    //
    // On a linear pattern a call is charged by the rule, never by the matcher that answers: a matches call 64 and the
    // subject's units; a scan 64; a next() 16 and the units from its position to where the paths of the pattern, run
    // all at once, stop (the end, when there is no match), and 4 and the match's units for its groups; besides, the
    // search for the literal by its positions and the linear matcher's own count wherever it runs. The VM and the
    // automata are free work; which of them answers is a matter of speed alone. A pattern only the VM runs is charged
    // the VM's own count and the search.

    private int[] caps(RegexRun run) {
        return run.scratch(RegexRun.CAPS, 2 * (groupCount + 1));
    }

    /** Sets the VM's allowance: {@code allow}, plus 16 per unit read beyond {@code from} when it {@code grows}. */
    private static void allow(RegexRun run, long allow, boolean grows, int from) {
        run.allow = allow;
        run.grows = grows;
        run.from = from;
    }

    private boolean matchesNow(RegexRun run) {
        int n = run.end - run.base;
        noteUse(run, n);
        int[] caps = caps(run);
        if (kind == NONLINEAR) {
            if (absent(run, run.base)) return false;
            run.vmCharged = true;
            run.used = 0;
            allow(run, Long.MAX_VALUE, false, run.base);
            return Vm.find(code, run, run.base, !xsd, true, caps) >= 0;
        }
        if (n < run.prefilterFrom || required == Literal.NONE) {
            // no search for the literal comes between the two charges: one add
            run.work.add(MATCHES + n);
        } else {
            run.work.add(MATCHES);
            if (absent(run, run.base)) return false;
            run.work.add(n);
        }
        run.vmCharged = false;
        run.used = 0;
        int force = run.force;
        if (force == RegexRun.FORCE_LINEAR) return pikeMatches(run, caps);
        if (force == RegexRun.FORCE_VM && code != null) {
            allow(run, Long.MAX_VALUE, false, run.base);
            return Vm.find(code, run, run.base, !xsd, true, caps) >= 0;
        }
        Automata a = automata;
        if (a == null && (force == RegexRun.FORCE_DFA || kind == LINEAR)) a = needAutomata(run);
        if (a != null && a.forward != null) return dfaMatches(a.forward, run);
        if (kind == PLAIN) {
            allow(run, 16L * n + 1024, false, run.base);
            int e = Vm.find(code, run, run.base, !xsd, false, caps);
            if (e >= 0 || e == Vm.FAIL) return e >= 0;
            if (a == null) {
                a = needAutomata(run);
                if (a != null && a.forward != null) return dfaMatches(a.forward, run);
            }
        }
        return pikeMatches(run, caps);
    }

    private boolean pikeMatches(RegexRun run, int[] caps) {
        run.pikeMatches++;
        return Pike.run(expanded(run), run, run.base, !xsd, true, -1, xsd, 2, caps) >= 0;
    }

    private boolean dfaMatches(Dfa f, RegexRun run) {
        if (xsd || endAnchored) return f.forward(run, run.base, false, true) >= 0;
        return f.forward(run, run.base, true, false) >= 0;
    }

    private static final int BY_VM = 0;
    private static final int BY_DFA = 1;
    private static final int BY_LINEAR = 2;

    /** Finds the next match of {@code s} at or after its position; false when there is none. */
    boolean next(Scan s, RegexRun run) {
        int p = s.pos;
        int[] caps = caps(run);
        if (kind == NONLINEAR) {
            if (!s.literalSought) {
                s.literalSought = true;
                if (absent(run, p)) return s.found(-1, -1, caps);
            }
            run.vmCharged = true;
            run.used = 0;
            allow(run, Long.MAX_VALUE, false, p);
            int e = Vm.find(code, run, p, true, true, caps);
            return s.found(e < 0 ? -1 : caps[0], e, caps);
        }
        if (!s.literalSought) {
            s.literalSought = true;
            if (absent(run, p)) {
                run.work.add(NEXT);
                return s.found(-1, -1, caps);
            }
        }
        if (startAnchored && p != run.base) {
            run.work.add(NEXT);
            return s.found(-1, -1, caps);
        }
        run.vmCharged = false;
        run.reach = p;
        run.chargedTo = p;
        try {
            int nslots = s.groups ? 2 * (groupCount + 1) : 2;
            int force = run.force;
            int e = Vm.FAIL;
            int by = -1;
            if (force == RegexRun.FORCE_VM && code != null) {
                run.used = 0;
                run.far = -1;
                allow(run, Long.MAX_VALUE, false, p);
                e = Vm.find(code, run, p, true, true, caps);
                if (e >= 0) run.stop = vmStop(run, e);
                by = BY_LINEAR;
            } else if (force == RegexRun.FORCE_LINEAR) {
                e = pikeLocate(run, p, nslots, caps);
                by = BY_LINEAR;
            } else {
                Automata a = automata;
                if (a == null && (force == RegexRun.FORCE_DFA || kind == LINEAR)) a = needAutomata(run);
                if (!located(a) && kind == PLAIN && !s.vmOff) {
                    run.used = s.vmUsed;
                    run.far = -1;
                    allow(run, 16L * (s.charged + NEXT), true, p);
                    e = Vm.find(code, run, p, true, false, caps);
                    s.vmUsed = run.used;
                    if (e >= 0 || e == Vm.FAIL) {
                        by = BY_VM;
                        if (e >= 0) run.stop = vmStop(run, e);
                    } else {
                        s.vmOff = true;
                        if (a == null) a = needAutomata(run);
                    }
                }
                if (by < 0) {
                    if (located(a)) {
                        e = dfaLocate(a, run, p, caps);
                        by = BY_DFA;
                    } else {
                        e = pikeLocate(run, p, nslots, caps);
                        by = BY_LINEAR;
                    }
                }
            }
            // the call's charge in one count: its fixed part, the units read beyond those the matchers charged as
            // they read, and the groups
            if (e < 0) {
                run.work.add(owed(run.chargedTo, run.end));
                return s.found(-1, -1, caps);
            }
            if (run.stop > run.reach) run.reach = run.stop;
            long due = owed(run.chargedTo, run.reach);
            run.chargedTo = run.reach;
            int start = caps[0];
            boolean groups = s.groups && groupCount > 0;
            if (groups) due += 4L + e - start;
            run.work.add(due);
            if (groups) {
                if (by == BY_DFA) {
                    groupsOf(run, start, e, caps, nslots);
                } else if (by == BY_VM && run.attemptWork > 16L * (e - start) + 64) {
                    pikeGroups(run, start, e, caps, nslots);
                }
            }
            return s.found(start, e, caps);
        } finally {
            run.chargedTo = -1;
        }
    }

    /** What a {@code next()} counts at its answer besides the groups: 16 and the units from {@code from} to {@code to}. */
    static long owed(int from, int to) { return NEXT + to - from; }

    /** A {@code next()} on a walk that has ended: on a linear pattern charged as one at the subject's end. */
    void ended(RegexRun run) {
        if (kind == NONLINEAR) return;
        run.work.add(NEXT);
        run.work.settle();
    }

    /** Where the paths of the pattern stop when the VM found the match that ends at {@code e}. */
    private static int vmStop(RegexRun run, int e) {
        int x = Math.max(e, run.far);
        if (x >= run.end) return run.end;
        run.cp(x);
        return x + run.n;
    }

    /** The next match by the automata: its end, its start in {@code caps[0]}; -1 when there is none. */
    private int dfaLocate(Automata a, RegexRun run, int p, int[] caps) {
        // the units the search reads before the forward automaton, counted with its first chunk
        int begin = p;
        if (leadUnit >= 0) {
            int k = run.unitIn(leadUnit, p);
            if (k < 0) {
                int stop = (int) Math.min(run.end, p + Work.CHUNK);
                run.reached(stop);
                run.free.add(stop - p);
                k = stop < run.end ? run.seek(leadUnit, stop) : -1;
                if (k < 0) {
                    run.stop = run.end;
                    return -1;
                }
                begin = k;
            }
            p = k;
        }
        int e = a.forward.forward(run, p, false, endAnchored, begin);
        if (e < 0) return -1;
        caps[0] = startAnchored ? run.base : leadOnce ? run.lastUnit(leadUnit, p, e) : a.reverse.backward(run, e, p);
        caps[1] = e;
        return e;
    }

    /** The next match by the linear matcher, with its groups when {@code nslots} asks for them. */
    private int pikeLocate(RegexRun run, int p, int nslots, int[] caps) {
        run.pikeLocates++;
        return Pike.run(expanded(run), run, p, true, false, -1, false, nslots, caps);
    }

    /**
     * Whether the subject lacks the literal every match contains at or after {@code from}, so has no match there. Asked
     * once a call or a walk, and only of a span long enough for the search to gain.
     */
    private boolean absent(RegexRun run, int from) {
        if (run.end - from < run.prefilterFrom) return false;
        Literal l = required();
        return l != Literal.NONE && l.find(run, from) < 0;
    }

    /**
     * The literal every match contains, or {@link Literal#NONE}; found once, on the first long call of a computed
     * pattern and by {@link #prepareLiteral} for a literal one, its bytes reported once.
     */
    Literal required() {
        Literal l = required;
        if (l != null) return l;
        l = Literal.of(tree);
        if (literal || owner == null) {
            required = l;
            return l;
        }
        return (Literal) owner.publish(this, REQUIRED, l, l.bytes());
    }

    /**
     * The groups of the match from {@code start} to {@code end}, which the automata located: from the VM, or the pass
     * without a stack, when the attempt from {@code start} stays within 16 × its units + 64 of the VM's count and within
     * the stack bound; else from the linear matcher, its count charged.
     */
    private void groupsOf(RegexRun run, int start, int end, int[] caps, int nslots) {
        if (kind == PLAIN && run.force != RegexRun.FORCE_LINEAR) {
            long allowance = 16L * (end - start) + 64;
            run.used = 0;
            allow(run, allowance, false, start);
            int e;
            if (code.straight && !run.noOnePass && !run.noPossessive) {
                run.straightPasses++;
                e = Vm.straight(code, run, start, caps);
            } else {
                e = Vm.find(code, run, start, false, false, caps);
            }
            if (e == end && run.attemptWork <= allowance) {
                caps[0] = start;
                caps[1] = end;
                return;
            }
        }
        pikeGroups(run, start, end, caps, nslots);
    }

    /** The groups of the match from {@code start} to {@code end} by the linear matcher, its count charged. */
    private void pikeGroups(RegexRun run, int start, int end, int[] caps, int nslots) {
        run.pikeGroups++;
        Pike.run(expanded(run), run, start, false, false, end, false, nslots, caps);
        caps[0] = start;
        caps[1] = end;
    }

    /** Whether a build is under way, for the tests. */
    boolean building() { return building != 0; }

    private boolean located(Automata a) { return a != null && a.forward != null && (a.reverse != null || startAnchored); }

    // ------------------------------------------------------------------ automata and the expanded program

    /** The expanded program with captures; built on first need, as free work, for a plain computed pattern. */
    private Expanded expanded(RegexRun run) { return expanded(run.free); }

    /**
     * The expanded program with captures, built on first use for a plain computed pattern, and by
     * {@link #prepareLiteral} for a literal one; its bytes are reported once.
     */
    private Expanded expanded(Work work) {
        Expanded x = expanded;
        if (x != null) return x;
        x = Expanded.of(tree, true, false, new Code.SetTable(), work);
        if (literal || owner == null) {
            expanded = x;
            return x;
        }
        return (Expanded) owner.publish(this, EXPANDED, x, x.bytes());
    }

    /** Counts a use of a computed pattern and builds its automata once the uses reach {@link #BUILD_AT}. */
    void noteUse(RegexRun run, int units) {
        if (literal || dfaTree == null || automata != null) return;
        int u = uses + 1 + units / 64;
        uses = u;
        if (u >= BUILD_AT && building == 0) startBuild(run);
    }

    /**
     * The build the use counter starts: taken by one call, which builds inside the claim unless automata are there by
     * then; a call that loses the field goes on by the VM.
     */
    private void startBuild(RegexRun run) {
        if (!BUILDING.compareAndSet(this, 0, 1)) return;
        try {
            synchronized (claim) {
                if (automata == null) {
                    if (owner != null) owner.at(50);
                    build(run);
                }
            }
        } finally {
            building = 0;
        }
    }

    /**
     * The automata a call needs: published ones; for a computed pattern without them, those this call builds inside the
     * claim, or those the build it waited for published. Inside the claim the meter is called with 0 first, so a call
     * whose run is past its deadline or interrupted ends there and builds nothing. Null when the pattern has none: it
     * cannot have them, or, being literal, had no room for them.
     */
    private Automata needAutomata(RegexRun run) {
        Automata a = automata;
        if (a != null || literal || dfaTree == null) return a;
        if (building != 0) waits.incrementAndGet();
        synchronized (claim) {
            run.free.meter.charge(0);
            a = automata;
            if (a != null) return a;
            building = 1;
            try {
                return build(run);
            } finally {
                building = 0;
            }
        }
    }

    /**
     * Builds the automata as free work, inside the claim, and publishes them with their bytes in one write. A build
     * that the meter or an error ends publishes nothing.
     */
    private Automata build(RegexRun run) {
        if (owner != null) owner.at(51);
        Automata a = buildAutomata(run.free);
        builds.incrementAndGet();
        if (owner == null) return automata = a;
        owner.at(52);
        a = (Automata) owner.publish(this, AUTOMATA, a, a.bytes());
        owner.at(53);
        return a;
    }

    /** The part {@code which} as published; null when it is not built. */
    Object part(int which) {
        return switch (which) {
            case REQUIRED -> required;
            case EXPANDED -> expanded;
            default -> automata;
        };
    }

    /** Publishes {@code part} as {@code which}, by one store. */
    void store(int which, Object part) {
        switch (which) {
            case REQUIRED -> required = (Literal) part;
            case EXPANDED -> expanded = (Expanded) part;
            default -> automata = (Automata) part;
        }
    }

    /** The bytes of the parts it has published: those built after its compile. */
    long partBytes() {
        Literal l = required;
        Expanded x = expanded;
        Automata a = automata;
        return (l == null ? 0 : l.bytes()) + (x == null || kind != PLAIN ? 0 : x.bytes()) + (a == null ? 0 : a.bytes());
    }

    /** The bytes it holds: those of its compile and of its parts. */
    long heldBytes() { return baseBytes + partBytes(); }

    /**
     * Prepares a literal pattern in full before its program is used: its automata within {@code room} bytes of tables,
     * its expanded program and the literal every match contains, all charged to {@code work}. A run then writes nothing
     * to it and takes no lock of it.
     */
    void prepareLiteral(Work work, Regexes.Room room) {
        if (dfaTree != null) {
            Automata a = buildAutomata(work);
            Dfa f = a.forward() != null && room.take(a.forward().bytes()) ? a.forward() : null;
            Dfa r = f != null && a.reverse() != null && room.take(a.reverse().bytes()) ? a.reverse() : null;
            automata = new Automata(f, r, (f == null ? 0 : f.bytes()) + (r == null ? 0 : r.bytes()));
            builds.incrementAndGet();
        }
        if (kind == PLAIN) expanded(work);
        required();
    }

    private Automata buildAutomata(Work work) {
        long budget = limits.dfaBuildWork();
        long before = work.total;
        Code.SetTable table = new Code.SetTable();
        Expanded fx = Expanded.of(dfaTree, false, false, table, work);
        boolean needReverse = !xsd && !startAnchored;
        Expanded rx = needReverse ? Expanded.of(dfaTree, false, true, table, work) : null;
        Dfa.Alphabet alpha = Dfa.Alphabet.of(fx.sets, work, budget - (work.total - before));
        if (alpha == null) return new Automata(null, null, 0);
        Dfa f = Dfa.build(fx, alpha, true, !xsd && !startAnchored, !xsd && !endAnchored, limits.dfaStates(),
                budget - (work.total - before), work);
        Dfa r = null;
        if (f != null && rx != null) {
            long start = work.total;
            r = Dfa.build(rx, alpha, false, false, false, limits.dfaStates(), budget - (work.total - start), work);
        }
        long bytes = (f == null ? 0 : f.bytes() + alpha.bytes() + fx.bytes()) + (r == null ? 0 : r.bytes() + rx.bytes());
        return new Automata(f, r, bytes);
    }
}
