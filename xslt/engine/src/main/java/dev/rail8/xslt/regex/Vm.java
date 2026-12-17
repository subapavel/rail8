package dev.rail8.xslt.regex;

import java.util.Arrays;

/**
 * The backtracking VM. Its stack is an {@code int[]} on the heap, grown by doubling up to {@code stackBytes}; a frame is
 * a choice to return to or a slot to restore. It never recurses. It counts work, one per instruction and one per eight
 * units a span consumes or the prefilter skips, and steps, one per frame popped. Its count is charged on a pattern only it
 * runs ({@link RegexRun#vmCharged}); on a linear pattern it is held to the run's allowance and calls the meter with 0. It
 * keeps the furthest position at which one of its paths failed ({@link RegexRun#far}), from which a walk's charge is
 * taken, and the count of the attempt that found the match ({@link RegexRun#attemptWork}).
 */
final class Vm {

    private Vm() {}

    /** No match. */
    static final int FAIL = -1;
    /** The work allowance was passed; another matcher finishes the call. */
    static final int ABORT = -2;
    /** The stack passed {@code stackBytes} on a pattern that may go on in the linear matcher. */
    static final int ABORT_STACK = -3;

    private static final int F_ALT = 1;
    private static final int F_CAP = 2;
    private static final int F_LOOP = 3;
    private static final int F_REP = 4;
    private static final int F_GSPAN = 5;
    private static final int F_LSPAN = 6;
    private static final int F_ITER = 7;

    /** Work counted between two looks at the allowance and two hand-overs to the meter at the most. */
    private static final int FLUSH = 4_096;
    /** The units a span, a back-reference or the prefilter reads between two hand-overs of their work. */
    private static final int SLICE = 8 * FLUSH;

    /**
     * Finds the first match in priority order that starts at {@code from} or, when {@code search}, at a later position.
     *
     * <p>{@code run.used} is held to the run's allowance ({@link RegexRun#over}).
     *
     * @param bounded whether the step bound applies and the stack bound ends the call with {@link RegexLimit}
     * @param caps at least {@code 2 * (c.groups + 1)} ints, which receive the match's start, end and groups as absolute
     *        positions, -1 for a group that took no part
     * @return the match's end; or FAIL, ABORT, ABORT_STACK
     */
    static int find(Code c, RegexRun run, int from, boolean search, boolean bounded, int[] caps) {
        Arrays.fill(caps, 0, 2 * (c.groups + 1), -1);
        int[] slots = run.scratch(RegexRun.SLOTS, c.loops + 3 * c.reps);
        int end = run.end;
        int q = from;
        while (true) {
            if (c.anchored && q != run.base) break;
            if (end - q < c.minLen) break;
            if (search) {
                if (c.prefix.length > 0) {
                    q = indexOf(c, run, q);
                    if (q == ABORT) return ABORT;
                } else if (c.first != null) {
                    q = skipTo(c.first, run, q);
                }
                if (q < 0) break;
            }
            if (run.over()) return ABORT;
            caps[0] = q;
            long before = run.used;
            run.leadEnd = -1;
            int e = attempt(c, run, q, caps, slots, bounded);
            if (e >= 0) run.attemptWork = run.used - before;
            if (e != FAIL) return e;
            if (!search || q >= end) break;
            // a failed start inside the leading span's run fails at every later start inside it: the VM's count is
            // free here, so the search goes on after that run
            if (run.leadEnd > q && !run.vmCharged) {
                q = run.leadEnd;
                continue;
            }
            run.cp(q);
            q += run.n;
        }
        return FAIL;
    }

    /** The first position at or after {@code from} whose code point is in {@code first}; -1 when there is none. */
    private static int skipTo(CharSet first, RegexRun run, int from) {
        int end = run.end;
        int mark = from;
        int q = from;
        while (q < end && !first.contains(run.cp(q))) {
            q += run.n;
            if (q - mark >= SLICE) {
                run.reached(q);
                flush(run, (q - mark) >> 3);
                mark = q;
            }
        }
        flush(run, (q - mark) >> 3);
        return q < end ? q : -1;
    }

    /**
     * The first position at or after {@code from} where the pattern's literal prefix stands; FAIL when there is none,
     * ABORT when the count passes the allowance. Every unit compared counts, an eighth of a unit of work each.
     */
    private static int indexOf(Code c, RegexRun run, int from) {
        int[] prefix = c.prefix;
        int end = run.end;
        long read = 0;
        outer:
        for (int i = from; i < end; ) {
            int k = i;
            for (int p : prefix) {
                if (k >= end || run.cp(k) != p) {
                    read += k - i + 1;
                    run.cp(i);
                    i += run.n;
                    if (read >= SLICE) {
                        run.reached(i);
                        flush(run, read >> 3);
                        read &= 7;
                        if (run.over()) return ABORT;
                    }
                    continue outer;
                }
                k += run.n;
            }
            flush(run, (read + k - i) >> 3);
            return i;
        }
        flush(run, read >> 3);
        return FAIL;
    }

    /**
     * What {@link #find} answers from {@code start} alone, for a program that makes no choice ({@link Code#straight}):
     * it follows the one path without pushing frames, and counts the same work and steps as the VM, a pop for each save
     * when the path fails, unit for unit and in the VM's slices of a span. It stops where the VM's frames would pass the
     * stack bound, and where the VM would look at its allowance and find it passed.
     */
    static int straight(Code c, RegexRun run, int start, int[] caps) {
        Arrays.fill(caps, 0, 2 * (c.groups + 1), -1);
        caps[0] = start;
        final int[] code = c.code;
        final CharSet[] sets = c.sets;
        final int end = run.end;
        final int base = run.base;
        final long stackInts = run.limits.stackBytes() / 4;
        // the ints the VM's frames would hold, three for each save
        int sp = 0;
        int pc = 0;
        int pos = start;
        int saves = 0;
        long before = run.used;
        long w = 0;
        int look = run.look(FLUSH);
        main:
        while (true) {
            if (++w >= look) {
                flush(run, w);
                w = 0;
                if (run.over()) return ABORT;
                look = run.look(FLUSH);
            }
            // the VM's stack bound, read from the frames it would hold
            if (sp + 8 > stackInts) {
                flush(run, w);
                return ABORT_STACK;
            }
            int cell = code[pc];
            switch (cell & 0xFF) {
                case Code.CHAR -> {
                    if (pos < end && run.cp(pos) == code[pc + 1]) {
                        pos += run.n;
                        pc += 4;
                        continue main;
                    }
                }
                case Code.SET -> {
                    if (pos < end && sets[code[pc + 1]].contains(run.cp(pos))) {
                        pos += run.n;
                        pc += 4;
                        continue main;
                    }
                }
                case Code.SPAN -> {
                    CharSet set = sets[code[pc + 1]];
                    int min = code[pc + 2];
                    int max = code[pc + 3];
                    int mark = pos;
                    int count = 0;
                    int slice = slice(look, w);
                    while ((max == Node.UNBOUNDED || count < max) && pos < end && set.contains(run.cp(pos))) {
                        pos += run.n;
                        count++;
                        if (pos - mark >= slice) {
                            flush(run, w + ((pos - mark) >> 3));
                            w = 0;
                            mark = pos;
                            if (run.over()) return ABORT;
                            look = run.look(FLUSH);
                            slice = slice(look, 0);
                        }
                    }
                    w += (pos - mark) >> 3;
                    if (count >= min) {
                        pc += 4;
                        continue main;
                    }
                }
                case Code.SAVE -> {
                    caps[code[pc + 1]] = pos;
                    saves++;
                    sp += 3;
                    pc += 4;
                    continue main;
                }
                case Code.BOL -> {
                    if (pos == base) {
                        pc += 4;
                        continue main;
                    }
                }
                case Code.EOL -> {
                    if (pos == end) {
                        pc += 4;
                        continue main;
                    }
                }
                case Code.MATCH -> {
                    if (!c.xsd || pos == end) {
                        caps[1] = pos;
                        flush(run, w);
                        run.attemptWork = run.used - before;
                        return pos;
                    }
                }
                default -> throw new IllegalStateException("not a straight program");
            }
            // the VM pops a frame for each save before it fails, and looks at its allowance as it pops
            for (int k = 0; k < saves; k++) {
                run.steps++;
                if (++w >= look) {
                    flush(run, w);
                    w = 0;
                    if (run.over()) return ABORT;
                    look = run.look(FLUSH);
                }
            }
            flush(run, w);
            Arrays.fill(caps, 0, 2 * (c.groups + 1), -1);
            return FAIL;
        }
    }

    private static int attempt(Code c, RegexRun run, int start, int[] caps, int[] slots, boolean bounded) {
        final int[] code = c.code;
        final CharSet[] sets = c.sets;
        final int end = run.end;
        final int base = run.base;
        final boolean possessiveOff = run.noPossessive;
        final long stepLimit = bounded ? run.limits.backtrackSteps() : Long.MAX_VALUE;
        final long stackInts = run.limits.stackBytes() / 4;
        int[] st = run.scratch(RegexRun.STACK, (int) Math.min(stackInts, 64));
        // the ints frames may take before the stack grows: never more than the bound, whatever an earlier call kept
        int room = (int) Math.min(st.length, stackInts);
        int sp = 0;
        int pc = 0;
        int pos = start;
        // the furthest position at which a path failed
        int far = run.far;
        long w = 0;
        int look = run.look(FLUSH);
        main:
        while (true) {
            if (++w >= look) {
                if (tick(run, w, far, pos)) return ABORT;
                w = 0;
                look = run.look(FLUSH);
            }
            int cell = code[pc];
            // make room for the largest frame an instruction pushes; the bound is read from the frames
            if (sp + 8 > room) {
                if (sp + 8 > stackInts) {
                    run.far = far;
                    flush(run, w);
                    if (bounded) throw new RegexLimit("stack");
                    return ABORT_STACK;
                }
                int[] bigger = run.scratch(RegexRun.STACK, (int) Math.min(stackInts, Math.max(2L * st.length, sp + 8)));
                if (bigger != st) {
                    System.arraycopy(st, 0, bigger, 0, sp);
                    st = bigger;
                }
                room = (int) Math.min(st.length, stackInts);
            }
            switch (cell & 0xFF) {
                case Code.CHAR -> {
                    if (pos < end && run.cp(pos) == code[pc + 1]) {
                        pos += run.n;
                        pc += 4;
                        continue main;
                    }
                }
                case Code.SET -> {
                    if (pos < end && sets[code[pc + 1]].contains(run.cp(pos))) {
                        pos += run.n;
                        pc += 4;
                        continue main;
                    }
                }
                case Code.SPAN -> {
                    CharSet set = sets[code[pc + 1]];
                    int min = code[pc + 2];
                    int max = code[pc + 3];
                    int mark = pos;
                    int count = 0;
                    int slice = slice(look, w);
                    while (count < min && pos < end && set.contains(run.cp(pos))) {
                        pos += run.n;
                        count++;
                        if (pos - mark >= slice) {
                            if (tick(run, w + ((pos - mark) >> 3), far, pos)) return ABORT;
                            w = 0;
                            mark = pos;
                            look = run.look(FLUSH);
                            slice = slice(look, 0);
                        }
                    }
                    if (count < min) {
                        w += (pos - mark) >> 3;
                        break;
                    }
                    int mode = cell >>> 8;
                    if (mode == Code.LAZY) {
                        w += (pos - mark) >> 3;
                        if (max == Node.UNBOUNDED || count < max) {
                            st[sp++] = pc;
                            st[sp++] = pos;
                            st[sp++] = count;
                            st[sp++] = F_LSPAN;
                        }
                        pc += 4;
                        continue main;
                    }
                    int low = pos;
                    while ((max == Node.UNBOUNDED || count < max) && pos < end && set.contains(run.cp(pos))) {
                        pos += run.n;
                        count++;
                        if (pos - mark >= slice) {
                            if (tick(run, w + ((pos - mark) >> 3), far, pos)) return ABORT;
                            w = 0;
                            mark = pos;
                            look = run.look(FLUSH);
                            slice = slice(look, 0);
                        }
                    }
                    w += (pos - mark) >> 3;
                    if (pc == c.lead) run.leadEnd = pos;
                    if (pos > low && (mode == Code.GREEDY || possessiveOff)) {
                        st[sp++] = pc + 4;
                        st[sp++] = low;
                        st[sp++] = pos;
                        st[sp++] = F_GSPAN;
                    }
                    pc += 4;
                    continue main;
                }
                case Code.SPLIT -> {
                    st[sp++] = code[pc + 2];
                    st[sp++] = pos;
                    st[sp++] = F_ALT;
                    pc = code[pc + 1];
                    continue main;
                }
                case Code.JMP -> {
                    pc = code[pc + 1];
                    continue main;
                }
                case Code.LOOPINIT -> {
                    int n = code[pc + 1];
                    st[sp++] = n;
                    st[sp++] = slots[n];
                    st[sp++] = F_LOOP;
                    slots[n] = -1;
                    pc += 4;
                    continue main;
                }
                case Code.LOOP -> {
                    int n = code[pc + 1];
                    if (slots[n] != pos) {
                        st[sp++] = n;
                        st[sp++] = slots[n];
                        st[sp++] = F_LOOP;
                        slots[n] = pos;
                        pc += 4;
                        continue main;
                    }
                }
                case Code.SAVE -> {
                    int n = code[pc + 1];
                    st[sp++] = n;
                    st[sp++] = caps[n];
                    st[sp++] = F_CAP;
                    caps[n] = pos;
                    pc += 4;
                    continue main;
                }
                case Code.BACKREF -> {
                    int g = code[pc + 1];
                    int gs = caps[2 * g];
                    int ge = caps[2 * g + 1];
                    if (gs < 0 || ge < 0) {
                        pc += 4;
                        continue main;
                    }
                    int len = ge - gs;
                    if ((cell >>> 8) == 0) {
                        if (end - pos >= len && sameUnits(run, gs, pos, len)) {
                            pos += len;
                            pc += 4;
                            continue main;
                        }
                    } else {
                        int i = gs;
                        int j = pos;
                        boolean same = true;
                        while (i < ge) {
                            int a = run.cp(i);
                            i += run.n;
                            if (j >= end) {
                                same = false;
                                break;
                            }
                            int b = run.cp(j);
                            j += run.n;
                            if (++w >= FLUSH) {
                                flush(run, w);
                                w = 0;
                            }
                            if (!Unicode.sameIgnoringCase(a, b)) {
                                same = false;
                                break;
                            }
                        }
                        if (same) {
                            pos = j;
                            pc += 4;
                            continue main;
                        }
                    }
                }
                case Code.BOL -> {
                    if (pos == base) {
                        pc += 4;
                        continue main;
                    }
                }
                case Code.EOL -> {
                    if (pos == end) {
                        pc += 4;
                        continue main;
                    }
                }
                case Code.MBOL -> {
                    if (pos == base || pos != end && run.unit(pos - 1) == '\n') {
                        pc += 4;
                        continue main;
                    }
                }
                case Code.MEOL -> {
                    if (pos < end ? run.unit(pos) == '\n' : pos == base || run.unit(pos - 1) != '\n') {
                        pc += 4;
                        continue main;
                    }
                }
                case Code.REPINIT -> {
                    int r = c.loops + 3 * code[pc + 1];
                    sp = pushRep(st, sp, r, slots);
                    slots[r] = 0;
                    slots[r + 1] = 0;
                    pc += 4;
                    continue main;
                }
                case Code.REPTEST -> {
                    int r = c.loops + 3 * code[pc + 1];
                    int min = code[pc + 2];
                    int max = code[pc + 3];
                    boolean leave = slots[r] >= min || slots[r + 1] != 0;
                    boolean iterate = max == Node.UNBOUNDED || slots[r] < max;
                    if (iterate && leave && (cell >>> 8) == Code.LAZY) {
                        st[sp++] = pc;
                        st[sp++] = pos;
                        st[sp++] = F_ITER;
                        pc = code[pc + 4];
                        continue main;
                    }
                    if (iterate) {
                        if (leave) {
                            st[sp++] = code[pc + 4];
                            st[sp++] = pos;
                            st[sp++] = F_ALT;
                        }
                        sp = pushRep(st, sp, r, slots);
                        slots[r + 2] = pos;
                        pc += 8;
                        continue main;
                    }
                    if (leave) {
                        pc = code[pc + 4];
                        continue main;
                    }
                }
                case Code.REPNEXT -> {
                    int test = code[pc + 2];
                    int r = c.loops + 3 * code[pc + 1];
                    int min = code[test + 2];
                    if (pos == slots[r + 2] && (slots[r] >= min || slots[r + 1] != 0)) break;
                    sp = pushRep(st, sp, r, slots);
                    if (pos == slots[r + 2]) slots[r + 1] = 1;
                    slots[r]++;
                    pc = test;
                    continue main;
                }
                case Code.MATCH -> {
                    if (!c.xsd || pos == end) {
                        caps[1] = pos;
                        run.far = far;
                        flush(run, w);
                        return pos;
                    }
                }
                default -> throw new IllegalStateException("bad instruction");
            }
            // backtrack: the path failed here
            if (pos > far) far = pos;
            while (true) {
                if (sp == 0) {
                    run.far = far;
                    flush(run, w);
                    return FAIL;
                }
                if (run.steps >= stepLimit) {
                    run.far = far;
                    flush(run, w);
                    throw new RegexLimit("backtrack steps");
                }
                run.steps++;
                if (++w >= look) {
                    if (tick(run, w, far, pos)) return ABORT;
                    w = 0;
                    look = run.look(FLUSH);
                }
                switch (st[--sp]) {
                    case F_ALT -> {
                        pos = st[--sp];
                        pc = st[--sp];
                        continue main;
                    }
                    case F_CAP -> {
                        int old = st[--sp];
                        caps[st[--sp]] = old;
                    }
                    case F_LOOP -> {
                        int old = st[--sp];
                        slots[st[--sp]] = old;
                    }
                    case F_REP -> {
                        int r = st[--sp];
                        slots[r + 2] = st[--sp];
                        slots[r + 1] = st[--sp];
                        slots[r] = st[--sp];
                    }
                    case F_GSPAN -> {
                        int cur = st[sp - 1];
                        int low = st[sp - 2];
                        int next = st[sp - 3];
                        run.cpBefore(cur);
                        cur = Math.max(low, cur - run.n);
                        if (cur > low) {
                            st[sp - 1] = cur;
                            sp++;
                        } else {
                            sp -= 3;
                        }
                        pc = next;
                        pos = cur;
                        continue main;
                    }
                    case F_LSPAN -> {
                        int count = st[sp - 1];
                        int cur = st[sp - 2];
                        int span = st[sp - 3];
                        int max = code[span + 3];
                        if (cur < end && sets[code[span + 1]].contains(run.cp(cur))) {
                            cur += run.n;
                            count++;
                            if (max == Node.UNBOUNDED || count < max) {
                                st[sp - 1] = count;
                                st[sp - 2] = cur;
                                sp++;
                            } else {
                                sp -= 3;
                            }
                            pc = span + 4;
                            pos = cur;
                            continue main;
                        }
                        if (cur > far) far = cur;
                        sp -= 3;
                    }
                    case F_ITER -> {
                        int at = st[--sp];
                        int test = st[--sp];
                        int r = c.loops + 3 * code[test + 1];
                        sp = pushRep(st, sp, r, slots);
                        slots[r + 2] = at;
                        pos = at;
                        pc = test + 8;
                        continue main;
                    }
                    default -> throw new IllegalStateException("bad frame");
                }
            }
        }
    }

    private static int pushRep(int[] st, int sp, int r, int[] slots) {
        st[sp++] = slots[r];
        st[sp++] = slots[r + 1];
        st[sp++] = slots[r + 2];
        st[sp++] = r;
        st[sp++] = F_REP;
        return sp;
    }

    /**
     * The units a span may read before the VM looks at its allowance: those whose work, an eighth of a unit each, brings
     * the {@code w} units counted to {@code look}, and {@link #SLICE} at the most.
     */
    private static int slice(int look, long w) {
        return (int) Math.min(SLICE, 8 * Math.max(1, look - w));
    }

    /** Counts {@code w} units of the VM's work: charged on a pattern only the VM runs, else free. */
    private static void flush(RegexRun run, long w) {
        run.used += w;
        if (run.vmCharged) run.work.add(w);
        else run.free.add(w);
    }

    /**
     * Counts {@code w} at a point where the VM adds up its count, after noting how far it has read; true when the count
     * has passed the allowance.
     */
    private static boolean tick(RegexRun run, long w, int far, int pos) {
        run.far = far;
        run.reached(Math.max(far, pos));
        flush(run, w);
        return run.over();
    }

    /** Compares two ranges of units in slices, counting one unit of work per eight units compared. */
    private static boolean sameUnits(RegexRun run, int a, int b, int len) {
        for (int done = 0; done < len; ) {
            int k = Math.min(SLICE, len - done);
            boolean same = run.text != null ? run.text.regionMatches(a + done, run.text, b + done, k)
                    : Arrays.equals(run.bytes, a + done, a + done + k, run.bytes, b + done, b + done + k);
            flush(run, k >> 3);
            if (!same) return false;
            done += k;
        }
        return true;
    }
}
