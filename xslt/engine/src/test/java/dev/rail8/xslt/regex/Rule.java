package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The charge of a regex call by its rule, worked out slowly from the pattern and the subject, and a recorder of the
 * public calls of one subject: a {@code matches}, then a walk without and one with groups, each call with its answer,
 * its fuel, its work and the linear matcher's part of that work.
 */
final class Rule {

    private Rule() {}

    /** One public call: what it answered and what it was charged. */
    record Call(String what, String answer, long fuel, long work, long linear) {}

    /** A subject in one of its forms: a String (0), UTF-8 bytes inside a larger array (1), ASCII bytes (2). */
    record Subject(String text, int form) {
        byte[] bytes() { return Probe.framed(text); }

        int base() { return form == 0 ? 0 : 3; }

        int end() { return form == 0 ? text.length() : base() + bytes().length - 6; }

        boolean matches(Regex r, RegexRun run) {
            if (form == 0) return r.matches(text, run);
            byte[] b = bytes();
            return r.matches(b, 3, b.length - 6, form == 2, run);
        }

        Scan scan(Regex r, boolean groups, RegexRun run) {
            if (form == 0) return r.scan(text, groups, run);
            byte[] b = bytes();
            return r.scan(b, 3, b.length - 6, form == 2, groups, run);
        }

        /** A run whose subject is this one, for the slow model to read. */
        RegexRun model() {
            RegexRun m = Probe.run();
            if (form == 0) {
                m.subject(text);
            } else {
                byte[] b = bytes();
                m.subject(b, 3, b.length - 6, form == 2);
            }
            return m;
        }
    }

    /** The subject's forms: a String, UTF-8 bytes, and ASCII bytes when it is ASCII. */
    static List<Subject> forms(String text) {
        List<Subject> out = new ArrayList<>(List.of(new Subject(text, 0), new Subject(text, 1)));
        if (Probe.isAscii(text)) out.add(new Subject(text, 2));
        return out;
    }

    /**
     * The calls of {@code subject}: {@code matches}, then a walk without groups and one with them. With {@code check},
     * each call's work is held to the rule; the linear matcher's count is the part the rule adds where it ran.
     */
    static List<Call> calls(Regex r, Subject subject, RegexRun run, Probe.Counting meter, boolean check) {
        List<Call> out = new ArrayList<>();
        RegexRun model = check ? subject.model() : null;
        long[] at = mark(run, meter);
        boolean m = subject.matches(r, run);
        Call c = call("matches", String.valueOf(m), run, meter, at);
        if (check) {
            int n = model.end - model.base;
            long search = search(r, model, model.base);
            long rule = Regex.MATCHES + Math.max(search, 0) + (search < 0 || !absent ? n : 0);
            assertThat(c.work()).as("matches").isEqualTo(rule + c.linear());
        }
        out.add(c);
        for (boolean groups : new boolean[] {false, true}) {
            at = mark(run, meter);
            Scan s = subject.scan(r, groups, run);
            out.add(call("scan", "", run, meter, at));
            if (check) assertThat(out.getLast().work()).isEqualTo(Regex.SCAN);
            boolean first = true;
            boolean ended = false;
            while (true) {
                int p = s.pos;
                at = mark(run, meter);
                boolean found = s.next();
                StringBuilder answer = new StringBuilder();
                if (found) {
                    answer.append(s.start()).append('-').append(s.end());
                    for (int g = 1; groups && g <= r.groupCount(); g++) answer.append(' ').append(s.start(g)).append('-').append(s.end(g));
                }
                c = call("next from " + p, answer.toString(), run, meter, at);
                out.add(c);
                if (check) {
                    long rule = Regex.NEXT;
                    boolean missing = false;
                    if (first) {
                        long search = search(r, model, p);
                        if (search >= 0) {
                            rule += search;
                            missing = absent;
                        }
                    }
                    if (ended) {
                        assertThat(found).isFalse();
                    } else if (missing) {
                        assertThat(found).isFalse();
                    } else if (r.startAnchored && p != model.base) {
                        assertThat(found).isFalse();
                    } else if (!found) {
                        rule += model.end - p;
                    } else {
                        int e = s.end() + model.base;
                        int st = s.start() + model.base;
                        rule += stop(r, model, p) - p;
                        if (groups && r.groupCount() > 0) rule += 4 + e - st;
                    }
                    assertThat(c.work()).as(c.what() + " " + c.answer()).isEqualTo(rule + c.linear());
                }
                first = false;
                // a zero-length match at the end is the walk's last; a call after it is charged as one at the end
                ended = found && s.start() == s.end() && s.end() + subject.base() == subject.end();
                if (!found) break;
            }
        }
        return out;
    }

    private static long[] mark(RegexRun run, Probe.Counting meter) {
        return new long[] {meter.fuel, run.work.total, run.pikeCharged};
    }

    private static Call call(String what, String answer, RegexRun run, Probe.Counting meter, long[] at) {
        long work = run.work.total - at[1];
        long fuel = meter.fuel - at[0];
        assertThat(fuel).as(what + ": a call is charged its work over eight, rounded up").isEqualTo((work + 7) / 8);
        return new Call(what, answer, fuel, work, run.pikeCharged - at[2]);
    }

    /** Whether the last {@link #search} found no occurrence. */
    private static boolean absent;

    /**
     * The work the search for the literal every match contains is charged from {@code p}: a unit per eight units to the
     * end of its first occurrence, or to the end; -1 when the call does not search. Sets {@link #absent}.
     */
    static long search(Regex r, RegexRun model, int p) {
        absent = false;
        if (model.end - p < Literal.FROM) return -1;
        Literal l = r.required();
        if (l == Literal.NONE) return -1;
        int at = -1;
        if (model.text != null) {
            at = model.text.indexOf(l.text, p);
        } else {
            for (int i = p; i + l.utf8.length <= model.end && at < 0; i++) {
                if (Arrays.equals(model.bytes, i, i + l.utf8.length, l.utf8, 0, l.utf8.length)) at = i;
            }
        }
        absent = at < 0;
        int len = model.text != null ? l.text.length() : l.utf8.length;
        int to = at < 0 ? model.end : at + len;
        return (to - p + 7) / 8;
    }

    /**
     * Where the paths of a pattern that can have automata stop when run all at once from {@code p}, in priority order,
     * one code point at a time: a new path starts at each position unless the pattern is start-anchored; once a path
     * has matched, the paths behind it are dropped and no new one starts (for an end-anchored pattern only a match at
     * the end counts); a path that has matched stays until the next code point is read.
     */
    static int stop(Regex r, RegexRun model, int p) {
        Expanded x = Expanded.of(r.dfaTree, false, false, new Code.SetTable(), new Work(Probe.FREE));
        boolean[] seen = new boolean[x.size];
        List<Integer> list = new ArrayList<>();
        boolean matched = false;
        int pos = p;
        while (true) {
            if (!matched && (!r.startAnchored || pos == model.base)) closure(x, 0, list, seen);
            if (!r.endAnchored || pos == model.end) {
                for (int i = 0; i < list.size(); i++) {
                    if (x.op[list.get(i)] == Code.MATCH) {
                        matched = true;
                        list = new ArrayList<>(list.subList(0, i + 1));
                        break;
                    }
                }
            }
            if (list.isEmpty()) return pos;
            if (pos >= model.end) return model.end;
            int c = model.cp(pos);
            int n = model.n;
            seen = new boolean[x.size];
            List<Integer> next = new ArrayList<>();
            for (int pc : list) {
                if (x.op[pc] == Code.SET && x.sets[x.a[pc]].contains(c)) closure(x, pc + 1, next, seen);
            }
            list = next;
            pos += n;
        }
    }

    /** Adds the places {@code pc} reaches without reading, in priority order, each once a position. */
    private static void closure(Expanded x, int pc, List<Integer> out, boolean[] seen) {
        if (seen[pc]) return;
        seen[pc] = true;
        switch (x.op[pc]) {
            case Code.SPLIT -> {
                closure(x, x.a[pc], out, seen);
                closure(x, x.b[pc], out, seen);
            }
            case Code.JMP -> closure(x, x.a[pc], out, seen);
            default -> out.add(pc);
        }
    }

    /** Whether a pattern has the automata both a {@code matches} and a walk use. */
    static boolean canHaveAutomata(Regex literal) {
        Regex.Automata a = literal.automata;
        return a != null && a.forward() != null && (a.reverse() != null || literal.startAnchored);
    }
}
