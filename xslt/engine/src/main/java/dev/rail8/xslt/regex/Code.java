package dev.rail8.xslt.regex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A pattern's VM program: an {@code int[]} of four cells per instruction (eight for {@code REPTEST}), the operation with
 * its mode and the operands, over a table of character sets stored once each; and the prefilter read off it.
 */
final class Code {

    static final int CHAR = 1;
    static final int SET = 2;
    static final int SPAN = 3;
    static final int SPLIT = 4;
    static final int JMP = 5;
    static final int LOOPINIT = 6;
    static final int LOOP = 7;
    static final int SAVE = 8;
    static final int BACKREF = 9;
    static final int BOL = 10;
    static final int EOL = 11;
    static final int MBOL = 12;
    static final int MEOL = 13;
    static final int REPINIT = 14;
    static final int REPTEST = 15;
    static final int REPNEXT = 16;
    static final int MATCH = 17;

    /** SPAN modes, in the bits above the operation. */
    static final int GREEDY = 0;
    static final int LAZY = 1;
    static final int POSSESSIVE = 2;

    /** The expanded size at or below which loops over groups are written out, and a pattern can be linear. */
    static final int EXPAND_LIMIT = 4_096;
    /** The bound of expanded size times capture slots for a linear pattern. */
    static final int LINEAR_CELLS = 262_144;

    final int[] code;
    final CharSet[] sets;
    final int loops;
    final int reps;
    /** The highest capturing group the program saves. */
    final int groups;
    final boolean xsd;
    /** Prefilter: every path meets {@code ^} before it consumes or matches. */
    final boolean anchored;
    /** Prefilter: the code points every match begins with. */
    final int[] prefix;
    /** Prefilter: the code points a match can begin with; null when it can begin with any, or be empty. */
    final CharSet first;
    /** Prefilter: the fewest code points a match consumes. */
    final int minLen;
    /**
     * Whether the program makes no choice: only characters, sets, possessive spans, saves and the anchors of the
     * subject's start and end. Such a program follows one path, so it runs without frames ({@link Vm#straight}).
     */
    final boolean straight;
    /**
     * The instruction of the span every path begins with, after saves alone: greedy or possessive, at least one unit,
     * unbounded, never jumped back to, in a program with no back-reference; -1 when there is none. A search that fails
     * from a start inside the run of units that span reads fails from every later start inside that run too.
     */
    final int lead;

    private Code(int[] code, CharSet[] sets, int loops, int reps, int groups, boolean xsd, int minLen) {
        this.code = code;
        this.sets = sets;
        this.loops = loops;
        this.reps = reps;
        this.xsd = xsd;
        this.minLen = minLen;
        this.groups = groups;
        this.anchored = anchored(code);
        this.prefix = prefix(code);
        this.first = first(code, sets);
        this.straight = straight(code);
        this.lead = lead(code);
    }

    private static int lead(int[] code) {
        int lead = 0;
        while (op(code[lead]) == SAVE) lead += 4;
        if (op(code[lead]) != SPAN || mode(code[lead]) == LAZY || code[lead + 2] < 1
                || code[lead + 3] != Node.UNBOUNDED) {
            return -1;
        }
        for (int pc = 0; pc < code.length; pc += width(code[pc])) {
            int target = switch (op(code[pc])) {
                case BACKREF -> -1;
                case SPLIT -> Math.min(code[pc + 1], code[pc + 2]);
                case JMP -> code[pc + 1];
                case REPTEST -> code[pc + 4];
                case REPNEXT -> code[pc + 2];
                default -> Integer.MAX_VALUE;
            };
            if (target <= lead) return -1;
        }
        return lead;
    }

    private static boolean straight(int[] code) {
        for (int pc = 0; pc < code.length; pc += width(code[pc])) {
            switch (op(code[pc])) {
                case CHAR, SET, SAVE, BOL, EOL, MATCH -> { }
                case SPAN -> {
                    if (mode(code[pc]) != POSSESSIVE) return false;
                }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }

    static int op(int cell) { return cell & 0xFF; }

    static int mode(int cell) { return cell >>> 8; }

    static int width(int cell) { return op(cell) == REPTEST ? 8 : 4; }

    long bytes() {
        long b = 64L + 4L * code.length + 16L * sets.length + 4L * prefix.length;
        for (CharSet s : sets) b += s.bytes();
        return b;
    }

    // ------------------------------------------------------------------ analysis of the tree

    /** The expanded size of {@code n}: its instructions with every quantifier written out, saturating at 4 097. */
    static long size(Node n) {
        long s = switch (n.kind) {
            case Node.CHAR, Node.SET, Node.BOL, Node.EOL, Node.MBOL, Node.MEOL, Node.BACKREF -> 1;
            case Node.GROUP -> size(n.kids[0]) + (n.value > 0 ? 2 : 0);
            case Node.CAT -> {
                long t = 0;
                for (Node k : n.kids) t = Math.min(EXPAND_LIMIT + 1, t + size(k));
                yield t;
            }
            case Node.ALT -> {
                long t = 2L * (n.kids.length - 1);
                for (Node k : n.kids) t = Math.min(EXPAND_LIMIT + 1, t + size(k));
                yield t;
            }
            default -> {
                long body = size(n.kids[0]);
                long t = (long) n.min * body;
                t += n.max == Node.UNBOUNDED ? body + 2 : (long) (n.max - n.min) * (body + 1);
                yield t;
            }
        };
        return Math.min(EXPAND_LIMIT + 1, s);
    }

    static boolean hasBackref(Node n) {
        if (n.kind == Node.BACKREF) return true;
        if (n.kids != null) for (Node k : n.kids) if (hasBackref(k)) return true;
        return false;
    }

    /** Whether a {@code *}, {@code +} or {@code {n,}} stands over a body that can match the zero-length string. */
    static boolean emptyLoop(Node n) {
        if (n.kind == Node.REP && n.max == Node.UNBOUNDED && n.kids[0].matchesEmpty()) return true;
        if (n.kids != null) for (Node k : n.kids) if (emptyLoop(k)) return true;
        return false;
    }

    /** Whether the tree holds an assertion. */
    static boolean hasAssertion(Node n) {
        if (n.assertion()) return true;
        if (n.kids != null) for (Node k : n.kids) if (hasAssertion(k)) return true;
        return false;
    }

    /** The fewest code points {@code n} consumes, saturating. */
    static int minLen(Node n) {
        long m = switch (n.kind) {
            case Node.CHAR, Node.SET -> 1;
            case Node.GROUP -> minLen(n.kids[0]);
            case Node.CAT -> {
                long t = 0;
                for (Node k : n.kids) t = Math.min(Integer.MAX_VALUE, t + minLen(k));
                yield t;
            }
            case Node.ALT -> {
                long t = Integer.MAX_VALUE;
                for (Node k : n.kids) t = Math.min(t, minLen(k));
                yield t;
            }
            case Node.REP -> (long) n.min * minLen(n.kids[0]);
            default -> 0;
        };
        return (int) Math.min(Integer.MAX_VALUE, m);
    }

    // ------------------------------------------------------------------ emitting the VM program

    /**
     * Compiles {@code tree}, which has {@code groups} capturing groups, into the VM program; loops over groups are
     * written out when {@code expandedSize} fits.
     */
    static Code compile(Node tree, int groups, long expandedSize, boolean xsd, Ctx ctx) throws RegexError {
        Emitter e = new Emitter(ctx, expandedSize <= EXPAND_LIMIT);
        e.emit(tree);
        e.op(MATCH, 0, 0, 0);
        int[] code = e.code.toArray();
        possessive(code, e.table.sets, ctx);
        Code c = new Code(code, e.table.sets.toArray(CharSet[]::new), e.loops, e.reps, groups, xsd, minLen(tree));
        ctx.work(code.length >> 2);
        if (c.bytes() > ctx.limits.programBytes()) {
            throw new RegexError(RegexError.Kind.LIMIT, "the pattern's program passes programBytes", -1);
        }
        return c;
    }

    /** Character sets stored once each. */
    static final class SetTable {
        final List<CharSet> sets = new ArrayList<>();
        private final Map<CharSet, Integer> index = new HashMap<>();

        int of(int[] ranges) {
            CharSet s = new CharSet(ranges);
            Integer k = index.get(s);
            if (k != null) return k;
            sets.add(s);
            index.put(s, sets.size() - 1);
            return sets.size() - 1;
        }
    }

    private static final class Emitter {
        final Ints code = new Ints(64);
        final SetTable table = new SetTable();
        final Ctx ctx;
        final boolean writeOut;
        int loops;
        int reps;

        Emitter(Ctx ctx, boolean writeOut) {
            this.ctx = ctx;
            this.writeOut = writeOut;
        }

        int pc() { return code.n; }

        int op(int op, int a, int b, int c) throws RegexError {
            int at = code.n;
            code.add(op, a);
            code.add(b, c);
            ctx.work(1);
            if (4L * code.n > ctx.limits.programBytes()) {
                throw new RegexError(RegexError.Kind.LIMIT, "the pattern's program passes programBytes", -1);
            }
            return at;
        }

        void emit(Node n) throws RegexError {
            switch (n.kind) {
                case Node.CHAR -> op(CHAR, n.value, 0, 0);
                case Node.SET -> op(SET, table.of(n.set), 0, 0);
                case Node.BOL -> op(BOL, 0, 0, 0);
                case Node.EOL -> op(EOL, 0, 0, 0);
                case Node.MBOL -> op(MBOL, 0, 0, 0);
                case Node.MEOL -> op(MEOL, 0, 0, 0);
                case Node.BACKREF -> op(BACKREF | (n.flag ? 1 << 8 : 0), n.value, 0, 0);
                case Node.GROUP -> {
                    if (n.value > 0) op(SAVE, 2 * n.value, 0, 0);
                    emit(n.kids[0]);
                    if (n.value > 0) op(SAVE, 2 * n.value + 1, 0, 0);
                }
                case Node.CAT -> {
                    for (Node k : n.kids) emit(k);
                }
                case Node.ALT -> {
                    int[] jumps = new int[n.kids.length - 1];
                    for (int i = 0; i < n.kids.length - 1; i++) {
                        int split = op(SPLIT, 0, 0, 0);
                        code.a[split + 1] = pc();
                        emit(n.kids[i]);
                        jumps[i] = op(JMP, 0, 0, 0);
                        code.a[split + 2] = pc();
                    }
                    emit(n.kids[n.kids.length - 1]);
                    for (int j : jumps) code.a[j + 1] = pc();
                }
                default -> rep(n);
            }
        }

        private void rep(Node n) throws RegexError {
            Node body = n.kids[0];
            if (body.single()) {
                int k = table.of(body.kind == Node.CHAR ? new int[] {body.value, body.value} : body.set);
                op(SPAN | (n.flag ? GREEDY : LAZY) << 8, k, n.min, n.max);
                return;
            }
            if (n.min == 0 && n.max == 1) {
                optional(body, n.flag);
                return;
            }
            if (writeOut) {
                for (int i = 0; i < n.min; i++) emit(body);
                if (n.max == Node.UNBOUNDED) {
                    int slot = loops++;
                    op(LOOPINIT, slot, 0, 0);
                    int head = op(LOOP, slot, 0, 0);
                    int split = op(SPLIT, 0, 0, 0);
                    int bodyAt = pc();
                    emit(body);
                    op(JMP, head, 0, 0);
                    targets(split, bodyAt, pc(), n.flag);
                } else {
                    int[] splits = new int[n.max - n.min];
                    for (int i = 0; i < splits.length; i++) {
                        splits[i] = op(SPLIT, 0, 0, 0);
                        code.a[splits[i] + 1] = pc();
                        emit(body);
                    }
                    for (int s : splits) targets(s, code.a[s + 1], pc(), n.flag);
                }
                return;
            }
            int r = reps++;
            op(REPINIT, r, 0, 0);
            int test = pc();
            code.add(REPTEST | (n.flag ? 0 : 1) << 8, r);
            code.add(n.min, n.max);
            code.add(0, 0);
            code.add(0, 0);
            ctx.work(1);
            emit(body);
            op(REPNEXT, r, test, 0);
            code.a[test + 4] = pc();
        }

        private void optional(Node body, boolean greedy) throws RegexError {
            int split = op(SPLIT, 0, 0, 0);
            int bodyAt = pc();
            emit(body);
            targets(split, bodyAt, pc(), greedy);
        }

        private void targets(int split, int body, int exit, boolean greedy) {
            code.a[split + 1] = greedy ? body : exit;
            code.a[split + 2] = greedy ? exit : body;
        }
    }

    // ------------------------------------------------------------------ possessive spans and the prefilter

    /**
     * Makes a greedy span possessive when no path from the instruction after it, through instructions that consume
     * nothing, meets an assertion other than {@code $}, a back-reference, or a consuming instruction whose set shares a
     * code point with the span's. Each instruction a walk visits counts a unit of work.
     */
    private static void possessive(int[] code, List<CharSet> sets, Ctx ctx) {
        int[] seen = new int[code.length];
        Ints todo = new Ints(8);
        int walk = 0;
        for (int pc = 0; pc < code.length; pc += width(code[pc])) {
            if (op(code[pc]) == SPAN && mode(code[pc]) == GREEDY
                    && disjointAfter(code, sets, pc, seen, ++walk, todo, ctx)) {
                code[pc] = SPAN | POSSESSIVE << 8;
            }
        }
    }

    /** Walks from the instruction after {@code span}; {@code seen} holds {@code walk} at each instruction visited. */
    private static boolean disjointAfter(int[] code, List<CharSet> sets, int span, int[] seen, int walk, Ints todo,
                                         Ctx ctx) {
        CharSet own = sets.get(code[span + 1]);
        todo.n = 0;
        todo.add(span + 4);
        while (todo.n > 0) {
            int pc = todo.a[--todo.n];
            if (seen[pc] == walk) continue;
            seen[pc] = walk;
            ctx.work(1);
            int cell = code[pc];
            switch (op(cell)) {
                case CHAR -> { if (own.contains(code[pc + 1])) return false; }
                case SET -> { if (own.overlaps(sets.get(code[pc + 1]))) return false; }
                case SPAN -> {
                    if (own.overlaps(sets.get(code[pc + 1]))) return false;
                    if (code[pc + 2] == 0) todo.add(pc + 4);
                }
                case SPLIT -> { todo.add(code[pc + 1]); todo.add(code[pc + 2]); }
                case JMP -> todo.add(code[pc + 1]);
                case REPTEST -> { todo.add(pc + 8); todo.add(code[pc + 4]); }
                case REPNEXT -> todo.add(code[pc + 2]);
                case LOOPINIT, LOOP, SAVE, REPINIT -> todo.add(pc + 4);
                case EOL, MATCH -> { }
                default -> { return false; }
            }
        }
        return true;
    }

    private static boolean anchored(int[] code) {
        boolean[] seen = new boolean[code.length];
        Ints todo = new Ints(8);
        todo.add(0);
        while (todo.n > 0) {
            int pc = todo.a[--todo.n];
            if (seen[pc]) continue;
            seen[pc] = true;
            int cell = code[pc];
            switch (op(cell)) {
                case BOL -> { }
                case SPLIT -> { todo.add(code[pc + 1]); todo.add(code[pc + 2]); }
                case JMP -> todo.add(code[pc + 1]);
                case REPTEST -> { todo.add(pc + 8); todo.add(code[pc + 4]); }
                case REPNEXT -> todo.add(code[pc + 2]);
                case LOOPINIT, LOOP, SAVE, REPINIT, EOL, MBOL, MEOL -> todo.add(pc + 4);
                default -> { return false; }
            }
        }
        return true;
    }

    /**
     * Whether a match holds the first unit of the prefix at its start alone: no instruction but the prefix's first reads
     * that unit, and no jump goes back to it. False also when an instruction's operand could point at or before it.
     */
    boolean leadOnce() {
        if (prefix.length == 0) return false;
        int lead = prefix[0];
        int at = 0;
        while (op(code[at]) == SAVE) at += 4;
        for (int pc = 0; pc < code.length; pc += width(code[pc])) {
            int cell = code[pc];
            switch (op(cell)) {
                case CHAR -> {
                    if (pc != at && code[pc + 1] == lead) return false;
                }
                case SET, SPAN -> {
                    if (sets[code[pc + 1]].contains(lead)) return false;
                }
                case BACKREF -> {
                    return false;
                }
                case SAVE, BOL, EOL, MBOL, MEOL, MATCH -> { }
                default -> {
                    for (int k = 1; k < width(cell); k++) if (code[pc + k] >= 0 && code[pc + k] <= at) return false;
                }
            }
        }
        return true;
    }

    private static int[] prefix(int[] code) {
        Ints out = new Ints(4);
        int pc = 0;
        while (true) {
            int op = op(code[pc]);
            if (op == SAVE) pc += 4;
            else if (op == CHAR) {
                out.add(code[pc + 1]);
                pc += 4;
            } else break;
        }
        return out.toArray();
    }

    private static CharSet first(int[] code, CharSet[] sets) {
        boolean[] seen = new boolean[code.length];
        Ints todo = new Ints(8);
        Ints ranges = new Ints(16);
        // the sets the first instruction may read, copied into ranges only when there is more than one source
        List<CharSet> found = new ArrayList<>(4);
        todo.add(0);
        while (todo.n > 0) {
            int pc = todo.a[--todo.n];
            if (seen[pc]) continue;
            seen[pc] = true;
            int cell = code[pc];
            switch (op(cell)) {
                case CHAR -> ranges.add(code[pc + 1], code[pc + 1]);
                case SET -> found.add(sets[code[pc + 1]]);
                case SPAN -> {
                    found.add(sets[code[pc + 1]]);
                    if (code[pc + 2] == 0) todo.add(pc + 4);
                }
                case SPLIT -> { todo.add(code[pc + 1]); todo.add(code[pc + 2]); }
                case JMP -> todo.add(code[pc + 1]);
                case REPTEST -> { todo.add(pc + 8); todo.add(code[pc + 4]); }
                case REPNEXT -> todo.add(code[pc + 2]);
                case MATCH, BACKREF -> { return null; }
                default -> todo.add(pc + 4);
            }
        }
        if (ranges.n == 0 && found.size() == 1) return found.get(0).isAll() ? null : found.get(0);
        for (CharSet f : found) addAll(ranges, f);
        long[] keyed = new long[ranges.n >> 1];
        for (int i = 0; i < keyed.length; i++) keyed[i] = (long) ranges.a[2 * i] << 32 | ranges.a[2 * i + 1];
        Arrays.sort(keyed);
        Ints merged = new Ints(ranges.n);
        for (long k : keyed) {
            int a = (int) (k >> 32);
            int b = (int) k;
            if (merged.n > 0 && a <= merged.a[merged.n - 1] + 1) merged.a[merged.n - 1] = Math.max(b, merged.a[merged.n - 1]);
            else merged.add(a, b);
        }
        CharSet s = new CharSet(merged.toArray());
        return s.isAll() ? null : s;
    }

    private static void addAll(Ints out, CharSet s) {
        for (int i = 0; i < s.ranges.length; i += 2) out.add(s.ranges[i], s.ranges[i + 1]);
    }
}
