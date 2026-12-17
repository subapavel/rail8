package dev.rail8.xslt.regex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * An automaton built ahead from an expanded program: the linear matcher's states computed in advance. Its alphabet is the
 * classes of code points no set of the pattern tells apart; its table is an {@code int[]} of states times classes, each
 * entry already multiplied by the number of classes. State 0 is dead and the accepting states have the highest numbers.
 */
final class Dfa {

    /** The most classes of code points an automaton has. */
    static final int MAX_CLASSES = 256;

    /** The place of the loop that consumes any code point and starts the pattern again. */
    private static final int SEARCH = -1;

    final int[] table;
    final int classes;
    final int start;
    final int acceptFrom;
    final Alphabet alphabet;
    /** The items its build visited, for the tests. */
    final long visits;

    private Dfa(int[] table, Alphabet alphabet, int start, int acceptFrom, long visits) {
        this.table = table;
        this.visits = visits;
        this.alphabet = alphabet;
        this.classes = alphabet.count;
        this.start = start;
        this.acceptFrom = acceptFrom;
    }

    long bytes() { return 48L + 4L * table.length; }

    boolean accepting(int s) { return s >= acceptFrom; }

    /** The classes of code points: a {@code byte[128]} below 128 and sorted ranges above. */
    static final class Alphabet {
        final byte[] ascii = new byte[128];
        final int[] starts;
        final int[] ids;
        final int count;
        /** For each set of the program, which classes it holds. */
        final boolean[][] in;

        private Alphabet(int[] starts, int[] ids, int count, boolean[][] in) {
            this.starts = starts;
            this.ids = ids;
            this.count = count;
            this.in = in;
            for (int c = 0; c < 128; c++) ascii[c] = (byte) classOf(c);
        }

        int classOf(int c) {
            int lo = 0;
            int hi = starts.length - 1;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (starts[mid] <= c) lo = mid;
                else hi = mid - 1;
            }
            return ids[lo];
        }

        long bytes() { return 64L + 128 + 8L * starts.length + (long) in.length * (16 + count); }

        /** The classes of {@code sets}, or null when there are more than 256 or the work passes {@code budget}. */
        static Alphabet of(CharSet[] sets, Work work, long budget) {
            Ints cuts = new Ints(64);
            cuts.add(0);
            for (CharSet s : sets) {
                for (int i = 0; i < s.ranges.length; i += 2) {
                    cuts.add(s.ranges[i]);
                    if (s.ranges[i + 1] < CharSet.MAX) cuts.add(s.ranges[i + 1] + 1);
                }
            }
            int[] points = Arrays.copyOf(cuts.a, cuts.n);
            Arrays.sort(points);
            int k = 0;
            for (int i = 0; i < points.length; i++) if (i == 0 || points[i] != points[i - 1]) points[k++] = points[i];
            points = Arrays.copyOf(points, k);
            long spent = points.length;
            work.add(points.length);
            int words = (sets.length + 63) >>> 6;
            long[] sig = new long[points.length * Math.max(1, words)];
            for (int s = 0; s < sets.length; s++) {
                int[] r = sets[s].ranges;
                for (int i = 0; i < r.length; i += 2) {
                    int from = Arrays.binarySearch(points, r[i]);
                    int to = r[i + 1] == CharSet.MAX ? points.length : Arrays.binarySearch(points, r[i + 1] + 1);
                    spent += to - from;
                    if (spent > budget) return null;
                    work.add(to - from);
                    for (int p = from; p < to; p++) sig[p * words + (s >>> 6)] |= 1L << s;
                }
            }
            Map<Sig, Integer> ids = new HashMap<>();
            Ints starts = new Ints(points.length);
            Ints classIds = new Ints(points.length);
            for (int p = 0; p < points.length; p++) {
                Sig key = new Sig(Arrays.copyOfRange(sig, p * words, p * words + words));
                Integer id = ids.get(key);
                if (id == null) {
                    if (ids.size() == MAX_CLASSES) return null;
                    id = ids.size();
                    ids.put(key, id);
                }
                if (classIds.n > 0 && classIds.a[classIds.n - 1] == id) continue;
                starts.add(points[p]);
                classIds.add(id);
            }
            int count = ids.size();
            boolean[][] in = new boolean[sets.length][count];
            for (Map.Entry<Sig, Integer> e : ids.entrySet()) {
                long[] bits = e.getKey().bits();
                for (int s = 0; s < sets.length; s++) in[s][e.getValue()] = (bits[s >>> 6] >>> s & 1) != 0;
            }
            work.add((long) sets.length * count);
            return new Alphabet(starts.toArray(), classIds.toArray(), count, in);
        }
    }

    private record Sig(long[] bits) {
        @Override
        public boolean equals(Object o) { return o instanceof Sig s && Arrays.equals(bits, s.bits); }

        @Override
        public int hashCode() { return Arrays.hashCode(bits); }

        @Override
        public String toString() { return Arrays.toString(bits); }
    }

    private record Key(int[] items) {
        @Override
        public boolean equals(Object o) { return o instanceof Key k && Arrays.equals(items, k.items); }

        @Override
        public int hashCode() { return Arrays.hashCode(items); }

        @Override
        public String toString() { return Arrays.toString(items); }
    }

    /** The bounds a build stops at; the build then has no automaton. */
    private static final class Stop extends Exception {
        private static final long serialVersionUID = 1L;

        Stop() { super(null, null, false, false); }
    }

    /**
     * Builds an automaton, or returns null when it passes {@code maxStates} or {@code budget} item visits.
     *
     * @param forward whether states are lists in priority order (forward) or sets (reverse)
     * @param search whether the lowest item of every state starts the pattern again, for a search
     * @param cut whether a state's list ends after its first MATCH
     */
    static Dfa build(Expanded x, Alphabet alphabet, boolean forward, boolean search, boolean cut, int maxStates, long budget,
                     Work work) {
        Builder b = new Builder(x, alphabet, forward, search, cut, maxStates, budget, work);
        try {
            return b.run();
        } catch (Stop stop) {
            return null;
        }
    }

    private static final class Builder {
        final Expanded x;
        final Alphabet alpha;
        final boolean forward;
        final boolean search;
        final boolean cut;
        final int maxStates;
        final long budget;
        final Work work;
        long spent;
        final int[] seen;
        int gen;
        final Ints stack = new Ints(16);
        final Map<Key, Integer> index = new HashMap<>();
        final List<int[]> states = new ArrayList<>();

        Builder(Expanded x, Alphabet alpha, boolean forward, boolean search, boolean cut, int maxStates, long budget,
                Work work) {
            this.x = x;
            this.alpha = alpha;
            this.forward = forward;
            this.search = search;
            this.cut = cut;
            this.maxStates = maxStates;
            this.budget = budget;
            this.work = work;
            this.seen = new int[x.size];
        }

        private void visit() throws Stop {
            if (++spent > budget) throw new Stop();
            work.add(1);
        }

        /** Adds the places {@code pc} reaches without consuming; false when the list was cut. */
        private boolean closure(int pc, Ints list) throws Stop {
            stack.n = 0;
            stack.add(pc);
            while (stack.n > 0) {
                int p = stack.a[--stack.n];
                if (seen[p] == gen) continue;
                seen[p] = gen;
                visit();
                switch (x.op[p]) {
                    case Code.SPLIT -> {
                        stack.add(x.b[p]);
                        stack.add(x.a[p]);
                    }
                    case Code.JMP -> stack.add(x.a[p]);
                    case Code.MATCH -> {
                        list.add(p);
                        if (cut) return false;
                    }
                    default -> list.add(p);
                }
            }
            return true;
        }

        private int intern(Ints list) throws Stop {
            int[] items;
            if (forward) {
                items = list.toArray();
            } else {
                items = list.toArray();
                Arrays.sort(items);
            }
            if (items.length == 0) return 0;
            Key k = new Key(items);
            Integer id = index.get(k);
            if (id != null) return id;
            if (states.size() >= maxStates) throw new Stop();
            int next = states.size();
            states.add(items);
            index.put(k, next);
            return next;
        }

        Dfa run() throws Stop {
            states.add(new int[0]);
            Ints list = new Ints(16);
            gen++;
            boolean open = closure(0, list);
            if (open && search) list.add(SEARCH);
            int first = intern(list);
            int classes = alpha.count;
            Ints table = new Ints(64 * classes);
            for (int c = 0; c < classes; c++) table.add(0);
            for (int s = 1; s < states.size(); s++) {
                int[] items = states.get(s);
                for (int c = 0; c < classes; c++) {
                    list.n = 0;
                    gen++;
                    for (int item : items) {
                        visit();
                        boolean go;
                        if (item == SEARCH) {
                            go = closure(0, list);
                            if (go) list.add(SEARCH);
                        } else if (x.op[item] == Code.SET && alpha.in[x.a[item]][c]) {
                            go = closure(item + 1, list);
                        } else {
                            go = true;
                        }
                        if (!go) break;
                    }
                    table.add(intern(list));
                }
            }
            // renumber: dead first, then the states that do not accept, then those that do
            int count = states.size();
            int[] order = new int[count];
            int[] rank = new int[count];
            int k = 0;
            for (int s = 0; s < count; s++) if (s == 0 || !accepts(states.get(s))) order[k++] = s;
            int acceptFrom = k;
            for (int s = 1; s < count; s++) if (accepts(states.get(s))) order[k++] = s;
            for (int i = 0; i < count; i++) rank[order[i]] = i;
            int[] out = new int[count * classes];
            for (int s = 0; s < count; s++) {
                for (int c = 0; c < classes; c++) out[rank[s] * classes + c] = rank[table.a[s * classes + c]] * classes;
            }
            return new Dfa(out, alpha, rank[first] * classes, acceptFrom * classes, spent);
        }

        private boolean accepts(int[] items) {
            for (int i : items) if (i >= 0 && x.op[i] == Code.MATCH) return true;
            return false;
        }
    }

    // ------------------------------------------------------------------ running

    private int next(int s, RegexRun r, int i) {
        int c = r.cp(i);
        return table[s + (c < 128 ? alphabet.ascii[c] : alphabet.classOf(c))];
    }

    /**
     * Runs forward from {@code from}: the last position at which the state accepts, or -1. With {@code any} it returns
     * at the first accepting position; with {@code atEnd} only the end of the subject counts. Without {@code any} it
     * leaves where it stopped reading in {@link RegexRun#stop}. Its reads are free work.
     */
    int forward(RegexRun r, int from, boolean any, boolean atEnd) {
        return forward(r, from, any, atEnd, from);
    }

    /**
     * {@link #forward(RegexRun, int, boolean, boolean)}, counting with its reads the units from {@code begin}, less than
     * a chunk before {@code from}, that the caller read and did not count.
     */
    int forward(RegexRun r, int from, boolean any, boolean atEnd, int begin) {
        int s = start;
        int end = r.end;
        int af = acceptFrom;
        int last = !atEnd && s >= af ? from : -1;
        boolean chunks = r.ascii && r.bytes != null || r.text != null;
        if (begin < from && (!chunks || any && last >= 0 || s == 0 || from >= end)) {
            // counted here when no chunk below counts it
            r.reached(from);
            r.free.add(from - begin);
            begin = from;
        }
        if (any && last >= 0) return last;
        boolean early = any && !atEnd;
        int i = from;
        if (r.ascii && r.bytes != null) {
            byte[] b = r.bytes;
            byte[] cls = alphabet.ascii;
            int[] t = table;
            while (i < end && s != 0) {
                int stop = (int) Math.min(end, begin + Work.CHUNK);
                while (i < stop) {
                    s = t[s + cls[b[i] & 0x7F]];
                    i++;
                    if (s >= af) {
                        last = i;
                        if (early) break;
                    } else if (s == 0) {
                        break;
                    }
                }
                r.reached(i);
                r.free.add(i - begin);
                begin = i;
                if (early && s >= af) return i;
            }
        } else if (r.text != null) {
            String text = r.text;
            byte[] cls = alphabet.ascii;
            int[] t = table;
            while (i < end && s != 0) {
                int stop = (int) Math.min(end, begin + Work.CHUNK);
                while (i < stop) {
                    char c = text.charAt(i);
                    if (c < 128) {
                        s = t[s + cls[c]];
                        i++;
                    } else {
                        s = next(s, r, i);
                        i += r.n;
                    }
                    if (s >= af) {
                        last = i;
                        if (early) break;
                    } else if (s == 0) {
                        break;
                    }
                }
                r.reached(i);
                r.free.add(i - begin);
                begin = i;
                if (early && s >= af) return i;
            }
        } else {
            long w = 0;
            while (i < end && s != 0) {
                s = next(s, r, i);
                i += r.n;
                if (++w == Work.CHUNK) {
                    r.reached(i);
                    r.free.add(w);
                    w = 0;
                }
                if (s >= af) {
                    last = i;
                    if (early) break;
                }
            }
            r.reached(i);
            r.free.add(w);
            if (early && s >= af) return i;
        }
        r.stop = i;
        if (atEnd) return i == end && s >= af ? end : -1;
        return last;
    }

    /**
     * Runs backward from {@code from} down to {@code low} at the least: the lowest position at which it accepts. Its
     * reads are free work.
     */
    int backward(RegexRun r, int from, int low) {
        int s = start;
        int first = s >= acceptFrom ? from : -1;
        int i = from;
        long w = 0;
        while (i > low && s != 0) {
            int c = r.cpBefore(i);
            i -= r.n;
            s = table[s + (c < 128 ? alphabet.ascii[c] : alphabet.classOf(c))];
            if (++w == Work.CHUNK) {
                r.free.add(w);
                w = 0;
            }
            if (s >= acceptFrom) first = i;
        }
        r.free.add(w);
        return first;
    }
}
