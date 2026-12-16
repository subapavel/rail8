package dev.rail8.xslt.regex;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A run of characters that every match of a pattern contains, taken from its tree, and the search for it in a subject.
 * A subject that does not contain it has no match, which one search finds out much faster than any matcher. The search
 * is charged a unit of work per eight units from where it starts to the end of the first occurrence, or to the subject's
 * end when there is none, rounded up; it reads at most {@link #WINDOW} units at a time and charges what it owes after each
 * read, so it can be interrupted. The literal is at most {@link #LONGEST} units long in either form, so the search
 * compares at most that many units at a position. Immutable.
 */
final class Literal {

    /** The shortest span the literal is searched in: on a shorter one a matcher answers about as fast as the search. */
    static final int FROM = 256;
    /** The units one read compares at most: its positions times the literal's length. */
    static final int WINDOW = 32_768;
    /** The longest literal kept, in {@code char}s and in UTF-8 bytes alike. */
    static final int LONGEST = 16;
    /** Characters from the most common to the least, roughly as they occur in text; any other is rarer than all. */
    private static final String COMMON = " etaoinsrhldcumfpgwybvk0123456789.,-'\"/:;()_\n\tETAOINSRHLDCUMFPGWYBVKxjqzXJQZ";

    /** What {@link #of} gives for a pattern without a literal; never searched. */
    static final Literal NONE = new Literal("");

    /** The literal as {@code char}s and as UTF-8 bytes. */
    final String text;
    final byte[] utf8;

    private Literal(String text) {
        this.text = text;
        this.utf8 = text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The literal of {@code tree}: of the runs of single characters its top level reads one after another (through
     * groups), the one whose rarest character is rarest, the longer on a tie, cut to the {@link #LONGEST} units around
     * that character; {@link #NONE} when there is none. U+FFFD and surrogates are left out, as a malformed subject reads
     * as U+FFFD without containing its units.
     */
    static Literal of(Node tree) {
        StringBuilder best = null;
        int bestRank = -1;
        StringBuilder run = new StringBuilder();
        int rank = -1;
        Node[] items = flat(tree);
        for (int i = 0; i <= items.length; i++) {
            Node n = i < items.length ? items[i] : null;
            if (n != null && n.kind == Node.CHAR && n.value != 0xFFFD && !(n.value >= 0xD800 && n.value <= 0xDFFF)) {
                run.appendCodePoint(n.value);
                rank = Math.max(rank, rank(n.value));
                continue;
            }
            if (!run.isEmpty() && (rank > bestRank || rank == bestRank && run.length() > best.length())) {
                best = run;
                bestRank = rank;
                run = new StringBuilder();
            } else {
                run.setLength(0);
            }
            rank = -1;
        }
        return best == null ? NONE : new Literal(around(best.toString(), bestRank));
    }

    /**
     * The longest part of {@code run} that holds its first character of rank {@code rarest} and is at most
     * {@link #LONGEST} UTF-8 bytes, so as many {@code char}s at most; grown from that character a character to the
     * right, then one to the left, in turn.
     */
    private static String around(String run, int rarest) {
        int[] cps = run.codePoints().toArray();
        int at = 0;
        while (rank(cps[at]) != rarest) at++;
        int from = at;
        int to = at + 1;
        int bytes = utf8Length(cps[at]);
        for (boolean grown = true; grown; ) {
            grown = false;
            if (to < cps.length && bytes + utf8Length(cps[to]) <= LONGEST) {
                bytes += utf8Length(cps[to++]);
                grown = true;
            }
            if (from > 0 && bytes + utf8Length(cps[from - 1]) <= LONGEST) {
                bytes += utf8Length(cps[--from]);
                grown = true;
            }
        }
        return new String(cps, from, to - from);
    }

    private static int utf8Length(int c) { return c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4; }

    /** The nodes {@code tree} reads one after another: the items of its sequences, through groups. */
    private static Node[] flat(Node tree) {
        List<Node> out = new ArrayList<>();
        flat(tree, out);
        return out.toArray(new Node[0]);
    }

    private static void flat(Node n, List<Node> out) {
        if (n.kind == Node.CAT) {
            for (Node k : n.kids) flat(k, out);
        } else if (n.kind == Node.GROUP) {
            flat(n.kids[0], out);
        } else {
            out.add(n);
        }
    }

    private static int rank(int c) {
        int i = c < 128 ? COMMON.indexOf(c) : -1;
        return i < 0 ? COMMON.length() : i;
    }

    /** The bytes this literal retains. */
    long bytes() { return text.isEmpty() ? 0 : 64L + 2L * text.length() + utf8.length; }

    /**
     * The first position at or after {@code from} where the literal starts in the run's subject and ends before its end;
     * -1 when there is none. Charges by the positions it covers, and calls the meter after each read, so at least every
     * {@link #WINDOW} units it compares.
     */
    int find(RegexRun run, int from) {
        int len = run.text != null ? text.length() : utf8.length;
        int positions = Math.max(1, WINDOW / len);
        int end = run.end;
        long owed = 0;
        int at = -1;
        for (int begin = from; begin <= end - len; ) {
            int stop = (int) Math.min(end, (long) begin + positions + len - 1);
            at = run.text != null ? in(run.text, begin, stop) : in(run.bytes, begin, stop);
            // the positions tried, each comparing the literal's units at the most
            run.compared += (long) ((at >= 0 ? at + 1 : stop - len + 1) - begin) * len;
            if (at >= 0) break;
            // what the units read so far owe: never more than the search's charge, whose end lies further on
            long now = (stop - from) >> 3;
            run.work.add(now - owed);
            owed = now;
            run.work.meter.charge(0);
            begin = stop - len + 1;
        }
        run.work.add(((at < 0 ? end : at + len) - from + 7L >> 3) - owed);
        return at;
    }

    private int in(String s, int begin, int stop) {
        return text.length() == 1 ? s.indexOf(text.charAt(0), begin, stop) : s.indexOf(text, begin, stop);
    }

    private int in(byte[] b, int begin, int stop) {
        byte first = utf8[0];
        int n = utf8.length;
        next:
        for (int i = begin; i <= stop - n; i++) {
            if (b[i] != first) continue;
            for (int k = 1; k < n; k++) if (b[i + k] != utf8[k]) continue next;
            return i;
        }
        return -1;
    }
}
