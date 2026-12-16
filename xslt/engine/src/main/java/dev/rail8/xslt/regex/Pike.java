package dev.rail8.xslt.regex;

import java.util.Arrays;

/**
 * The linear matcher: the expanded program over all paths at once. Its threads are kept in priority order, each place in
 * the program is entered at most once per position of the subject (the first path to reach it keeps it), and each thread
 * has its own captures. When a thread reaches MATCH it is recorded and the threads behind it are dropped; the last one
 * recorded is the answer. Its work is at most the subject's length times the program's size: one unit per thread step,
 * all of it charged. It leaves where it stopped reading in {@link RegexRun#stop}.
 */
final class Pike {

    private Pike() {}

    /**
     * Runs {@code x} from {@code from}.
     *
     * @param search whether a new attempt joins at the lowest priority at each position until a match is recorded
     * @param any whether to stop at the first match recorded, for a yes or no answer
     * @param knownEnd the end of the match when it is known, so the run stops there; -1 otherwise
     * @param xsd whether MATCH counts only at the end of the subject
     * @param nslots the capture slots wanted: 2 for the match alone, 2 * (groups + 1) for its groups
     * @param out receives the match's start, end and groups, absolute; -1 for a group that took no part
     * @return the match's end, or -1
     */
    static int run(Expanded x, RegexRun r, int from, boolean search, boolean any, int knownEnd, boolean xsd, int nslots,
                   int[] out) {
        int size = x.size;
        int listInts = size + size * nslots;
        int pikeInts = 2 * listInts + 4 * size + 4 + nslots;
        // lists larger than 64 KiB are charged a unit of work per 16 bytes, by what this call needs
        long need = (long) pikeInts + size;
        if (need * 4 > 65_536) {
            r.work.add(need * 4 / 16);
            r.pikeCharged += need * 4 / 16;
        }
        int[] ints = r.scratch(RegexRun.PIKE, pikeInts);
        int[] marks = r.scratch(RegexRun.MARKS, size);
        // two lists of up to size threads: pcs at [list, list + size), captures at [list + size, list + listInts)
        int cl = 0;
        int nl = listInts;
        int dfs = 2 * listInts;
        int cur = dfs + 4 * size + 4;
        int cn = 0;
        int end = r.end;
        int pos = from;
        int found = -1;
        r.pikeWork = 0;
        int gen = r.nextGen(marks);
        while (true) {
            if (search ? found < 0 : pos == from) {
                Arrays.fill(ints, cur, cur + nslots, -1);
                ints[cur] = pos;
                cn = closure(x, r, ints, marks, gen, 0, pos, cl, cn, cur, dfs, nslots, size);
            }
            if (cn == 0) {
                if (!search || found >= 0 || pos >= end) break;
                r.cp(pos);
                pos += r.n;
                gen = r.nextGen(marks);
                r.pikeWork++;
                settle(r, false, pos);
                continue;
            }
            int c = 0;
            int next = pos;
            if (pos < end) {
                c = r.cp(pos);
                next = pos + r.n;
            }
            int ngen = r.nextGen(marks);
            int nn = 0;
            for (int i = 0; i < cn; i++) {
                int pc = ints[cl + i];
                r.pikeWork++;
                if (x.op[pc] == Code.SET) {
                    if (pos < end && x.sets[x.a[pc]].contains(c)) {
                        System.arraycopy(ints, cl + size + i * nslots, ints, cur, nslots);
                        nn = closure(x, r, ints, marks, ngen, pc + 1, next, nl, nn, cur, dfs, nslots, size);
                    }
                } else if (!xsd || pos == end) {
                    found = pos;
                    System.arraycopy(ints, cl + size + i * nslots, out, 0, nslots);
                    out[1] = pos;
                    if (any) {
                        settle(r, true, pos);
                        r.stop = pos;
                        return found;
                    }
                    break;
                }
            }
            settle(r, false, pos);
            if (pos >= end || pos == knownEnd) break;
            int t = cl;
            cl = nl;
            nl = t;
            cn = nn;
            pos = next;
            gen = ngen;
        }
        settle(r, true, pos);
        r.stop = pos;
        return found;
    }

    /** Charges the count so far when it is large enough or {@code all}, noting the position read up to. */
    private static void settle(RegexRun r, boolean all, int pos) {
        if (all || r.pikeWork >= 4_096) {
            r.reached(pos);
            r.work.add(r.pikeWork);
            r.pikeCharged += r.pikeWork;
            r.pikeWork = 0;
        }
    }

    /**
     * Adds the threads that the path from {@code pc0} at {@code pos} reaches without consuming, in priority order, to the
     * list at {@code list} holding {@code count} threads, each with a copy of the captures at {@code cur}; returns the new
     * count. The depth-first walk keeps its entries at {@code dfs}: a place to visit, or a capture slot to restore.
     */
    private static int closure(Expanded x, RegexRun r, int[] ints, int[] marks, int gen, int pc0, int pos, int list,
                               int count, int cur, int dfs, int nslots, int size) {
        int sp = dfs;
        ints[sp++] = pc0;
        ints[sp++] = 0;
        while (sp > dfs) {
            int v = ints[--sp];
            int pc = ints[--sp];
            if (pc < 0) {
                ints[cur - pc - 1] = v;
                continue;
            }
            if (marks[pc] == gen) continue;
            marks[pc] = gen;
            r.pikeWork++;
            int next = -1;
            switch (x.op[pc]) {
                case Code.JMP -> next = x.a[pc];
                case Code.SPLIT -> {
                    ints[sp++] = x.b[pc];
                    ints[sp++] = 0;
                    next = x.a[pc];
                }
                case Code.SAVE -> {
                    int slot = x.a[pc];
                    if (slot < nslots) {
                        ints[sp++] = -slot - 1;
                        ints[sp++] = ints[cur + slot];
                        ints[cur + slot] = pos;
                    }
                    next = pc + 1;
                }
                case Code.BOL -> { if (pos == r.base) next = pc + 1; }
                case Code.EOL -> { if (pos == r.end) next = pc + 1; }
                case Code.MBOL -> { if (pos == r.base || pos != r.end && r.unit(pos - 1) == '\n') next = pc + 1; }
                case Code.MEOL -> {
                    if (pos < r.end ? r.unit(pos) == '\n' : pos == r.base || r.unit(pos - 1) != '\n') next = pc + 1;
                }
                default -> {
                    ints[list + count] = pc;
                    System.arraycopy(ints, cur, ints, list + size + count * nslots, nslots);
                    count++;
                }
            }
            if (next >= 0) {
                ints[sp++] = next;
                ints[sp++] = 0;
            }
        }
        return count;
    }
}
