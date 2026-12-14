package dev.rail8.xslt.regex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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

    private static final int NONE = 0;
    private static final int BUILDING = 1;
    private static final int DONE = 2;

    /** The uses of a computed pattern at which its automata are built. */
    static final int BUILD_AT = 256;

    final Dialect dialect;
    final boolean xsd;
    final int groupCount;
    final boolean matchesEmpty;
    final List<String> warnings;
    final int kind;
    final Code code;
    final RegexLimits limits;
    final Regexes owner;
    final boolean literal;
    private final Node tree;
    /** The tree the automata are built from, without a leading {@code ^} and a trailing {@code $}; null without automata. */
    private final Node dfaTree;
    final boolean startAnchored;
    final boolean endAnchored;
    private final long baseBytes;
    /** The work counted by the compile: the parse and the program, never an automaton. */
    private final long compileWork;
    /** The literal every match contains, found on the first call that searches it; null until then. */
    private volatile Literal required;

    private volatile Expanded expanded;
    volatile Automata automata;
    private final AtomicInteger state = new AtomicInteger(NONE);
    /** The uses of a computed pattern; a plain field, a lost update only delays the build. */
    private int uses;
    /** The automata builds, for the tests. */
    final AtomicInteger builds = new AtomicInteger();

    // the cache's bookkeeping, guarded by the owner
    Regexes.Key key;
    boolean dropped;
    long counted;

    /** The two automata of a pattern; either may be missing when a bound stopped its build. */
    record Automata(Dfa forward, Dfa reverse, long bytes) {}

    private Regex(Dialect dialect, int groupCount, List<String> warnings, int kind, Node tree, Node dfaTree,
                  boolean startAnchored, boolean endAnchored, Code code, Expanded expanded, RegexLimits limits,
                  Regexes owner, boolean literal, long compileWork) {
        this.dialect = dialect;
        this.xsd = dialect != Dialect.XPATH;
        this.groupCount = groupCount;
        this.matchesEmpty = tree.matchesEmpty();
        this.warnings = warnings;
        this.kind = kind;
        this.tree = tree;
        this.dfaTree = dfaTree;
        this.startAnchored = startAnchored;
        this.endAnchored = endAnchored;
        this.code = code;
        this.expanded = expanded;
        this.limits = limits;
        this.owner = owner;
        this.literal = literal;
        this.compileWork = compileWork;
        this.baseBytes = 128 + treeBytes(tree) + (code == null ? 0 : code.bytes()) + (expanded == null ? 0 : expanded.bytes());
    }

    static Regex compile(String pattern, String flags, Dialect dialect, Regexes owner, boolean literal, Ctx ctx)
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
        return new Regex(dialect, groups[0], dialect == Dialect.XSD11 ? List.copyOf(warnings) : List.of(), kind, tree,
                eligible ? stripped : null, sa, ea, code, expanded, ctx.limits, owner, literal, ctx.work.total);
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

    /** What {@code matches} answers for the zero-length subject. */
    public boolean matchesEmpty() { return matchesEmpty; }

    /** XSD11 only: the block names that were not recognized. */
    public List<String> warnings() { return warnings; }

    /**
     * The fuel the compile of this pattern charged its meter: its parse and its program, not the automata built for it
     * ahead or later. The same for an equal pattern, flags, dialect and limits, whether or not a cache served it.
     */
    public long compileFuel() { return (compileWork + 7) / 8; }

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
        } finally {
            run.work.settle();
        }
        return new Scan(this, run, utf8, null, off, off + len, ascii, groups);
    }

    /** The matches of the pattern in the subject, from left to right. Dialect XPATH only. */
    public Scan scan(String subject, boolean groups, RegexRun run) {
        if (xsd) throw new IllegalStateException("scan is for the XPATH dialect");
        run.subject(subject);
        try {
            noteUse(run, subject.length());
        } finally {
            run.work.settle();
        }
        return new Scan(this, run, null, subject, 0, subject.length(), false, groups);
    }

    // ------------------------------------------------------------------ the route of a call

    private int[] caps(RegexRun run) {
        return run.scratch(RegexRun.CAPS, 2 * (groupCount + 1));
    }

    private boolean matchesNow(RegexRun run) {
        int units = run.end - run.base;
        noteUse(run, units);
        if (absent(run, run.base)) return false;
        int force = run.force;
        int[] caps = caps(run);
        if (kind == NONLINEAR) {
            run.used = 0;
            return Vm.find(code, run, run.base, !xsd, Long.MAX_VALUE, true, caps) >= 0;
        }
        Automata a = force == RegexRun.FORCE_DFA ? ensureAutomata(run) : automata;
        boolean dfa = force != RegexRun.FORCE_VM && force != RegexRun.FORCE_LINEAR && a != null && a.forward != null;
        if (dfa) return dfaMatches(a.forward, run);
        if (kind == PLAIN && force != RegexRun.FORCE_LINEAR) {
            run.used = 0;
            long budget = force == RegexRun.FORCE_VM ? Long.MAX_VALUE : 16L * units + 1024;
            int e = Vm.find(code, run, run.base, !xsd, budget, force == RegexRun.FORCE_VM, caps);
            if (e >= 0) return true;
            if (e == Vm.FAIL) return false;
            if (e == Vm.ABORT) {
                a = handover(run);
                if (a != null && a.forward != null) return dfaMatches(a.forward, run);
            }
        }
        return Pike.run(expanded(run.work), run, run.base, !xsd, true, -1, xsd, 2, caps) >= 0;
    }

    private boolean dfaMatches(Dfa f, RegexRun run) {
        if (xsd || endAnchored) return f.forward(run, run.base, false, true) >= 0;
        return f.forward(run, run.base, true, false) >= 0;
    }

    /** Finds the next match of {@code s} at or after its position; false when there is none. */
    boolean next(Scan s, RegexRun run) {
        int p = s.pos;
        int force = run.force;
        int[] caps = caps(run);
        int nslots = s.groups ? 2 * (groupCount + 1) : 2;
        if (!s.literalSought) {
            s.literalSought = true;
            if (absent(run, p)) return s.found(-1, -1, caps);
        }
        int e;
        if (kind == NONLINEAR) {
            run.used = 0;
            e = Vm.find(code, run, p, true, Long.MAX_VALUE, true, caps);
            return s.found(e < 0 ? -1 : caps[0], e, caps);
        }
        Automata a = force == RegexRun.FORCE_DFA ? ensureAutomata(run) : automata;
        boolean dfa = force != RegexRun.FORCE_VM && force != RegexRun.FORCE_LINEAR && located(a);
        if (!dfa && kind == PLAIN && force != RegexRun.FORCE_LINEAR && !s.vmOff) {
            run.used = s.vmUsed;
            long budget = force == RegexRun.FORCE_VM ? Long.MAX_VALUE : s.allowance;
            e = Vm.find(code, run, p, true, budget, force == RegexRun.FORCE_VM, caps);
            s.vmUsed = run.used;
            if (e >= 0 || e == Vm.FAIL) return s.found(e < 0 ? -1 : caps[0], e, caps);
            s.vmOff = true;
            if (e == Vm.ABORT) {
                a = handover(run);
                dfa = located(a);
            }
        }
        if (dfa) {
            if (startAnchored && p != run.base) return s.found(-1, -1, caps);
            e = a.forward.forward(run, p, false, endAnchored);
            if (e < 0) return s.found(-1, -1, caps);
            int start = startAnchored ? run.base : a.reverse.backward(run, e, p);
            if (s.groups && groupCount > 0) groupsOf(run, start, e, caps, nslots);
            caps[0] = start;
            caps[1] = e;
            return s.found(start, e, caps);
        }
        e = Pike.run(expanded(run.work), run, p, true, false, -1, false, nslots, caps);
        return s.found(e < 0 ? -1 : caps[0], e, caps);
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
    private Literal required() {
        Literal l = required;
        if (l != null) return l;
        l = Literal.of(tree);
        synchronized (this) {
            if (required != null) return required;
            required = l;
        }
        if (owner != null && l.bytes() > 0) owner.grew(this, l.bytes());
        return l;
    }

    /** The groups of the match from {@code start} to {@code end}, which the automata located. */
    private void groupsOf(RegexRun run, int start, int end, int[] caps, int nslots) {
        if (kind == PLAIN && run.force != RegexRun.FORCE_LINEAR) {
            run.used = 0;
            long budget = run.force == RegexRun.FORCE_VM ? Long.MAX_VALUE : 16L * (end - start) + 64;
            boolean bounded = run.force == RegexRun.FORCE_VM;
            int e;
            if (code.straight && !run.noOnePass && !run.noPossessive) {
                run.straightPasses++;
                e = Vm.straight(code, run, start, budget, caps);
            } else {
                e = Vm.find(code, run, start, false, budget, bounded, caps);
            }
            if (e == end) return;
        }
        Pike.run(expanded(run.work), run, start, false, false, end, false, nslots, caps);
    }

    private boolean located(Automata a) { return a != null && a.forward != null && (a.reverse != null || startAnchored); }

    // ------------------------------------------------------------------ automata and the expanded program

    /**
     * The expanded program with captures, built on first use for a plain computed pattern, and by
     * {@link #prepareLiteral} for a literal one; its bytes are reported once.
     */
    private Expanded expanded(Work work) {
        Expanded x = expanded;
        if (x != null) return x;
        x = Expanded.of(tree, true, false, new Code.SetTable(), work);
        synchronized (this) {
            if (expanded != null) return expanded;
            expanded = x;
        }
        if (owner != null) owner.grew(this, x.bytes());
        return x;
    }

    /** Counts a use of a computed pattern and builds its automata once the uses reach {@link #BUILD_AT}. */
    void noteUse(RegexRun run, int units) {
        if (literal || dfaTree == null || state.get() == DONE) return;
        int u = uses + 1 + units / 64;
        uses = u;
        if (u >= BUILD_AT && state.get() == NONE) build(run.work);
    }

    /** After the VM passed its allowance: the automata if published, else a build if none is under way. */
    private Automata handover(RegexRun run) {
        Automata a = automata;
        if (a != null || literal || dfaTree == null) return a;
        if (state.get() == NONE) build(run.work);
        return automata;
    }

    /** The automata for a forced run of the tests: built now if they can be. */
    private Automata ensureAutomata(RegexRun run) {
        if (!literal && dfaTree != null && state.get() == NONE) build(run.work);
        return automata;
    }

    /** Builds and publishes the automata, by one thread at a time; a build that the meter ends publishes nothing. */
    private void build(Work work) {
        if (!state.compareAndSet(NONE, BUILDING)) return;
        Automata a = null;
        try {
            a = buildAutomata(work);
            automata = a;
            builds.incrementAndGet();
        } finally {
            if (a != null) {
                state.set(DONE);
                if (owner != null && a.bytes() > 0) owner.grew(this, a.bytes());
            } else {
                state.set(NONE);
            }
        }
    }

    /**
     * Prepares a literal pattern in full before its program is used: its automata within {@code room} bytes of tables,
     * its expanded program and the literal every match contains.
     */
    void prepareLiteral(Work work, Regexes.Room room) {
        if (dfaTree != null) {
            Automata a = buildAutomata(work);
            Dfa f = a.forward() != null && room.take(a.forward().bytes()) ? a.forward() : null;
            Dfa r = f != null && a.reverse() != null && room.take(a.reverse().bytes()) ? a.reverse() : null;
            automata = new Automata(f, r, (f == null ? 0 : f.bytes()) + (r == null ? 0 : r.bytes()));
            builds.incrementAndGet();
        }
        // a literal pattern is prepared in full: a run then writes nothing to it and takes no lock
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
