package dev.rail8.xslt.run;

import dev.rail8.xslt.regex.Dialect;
import dev.rail8.xslt.regex.Regex;
import dev.rail8.xslt.regex.RegexError;
import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.regex.Replacement;
import dev.rail8.xslt.regex.Scan;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xml.TreeWriter;
import dev.rail8.xslt.xml.XmlRuntime;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static dev.rail8.xslt.run.Functions.str;
import static dev.rail8.xslt.run.Functions.string;

/**
 * The functions that read a regular expression: {@code fn:matches}, {@code fn:replace}, {@code fn:tokenize} and
 * {@code fn:analyze-string}. A call whose pattern and flags are constants compiles its pattern when the program is
 * built, into the program's literal patterns; an error of that pattern other than a limit is raised where the call is
 * evaluated. Any other call takes its pattern from the run's {@link dev.rail8.xslt.regex.Regexes}, and remembers for the
 * rest of the run the last pattern and flags it compiled, so a call that repeats them asks for nothing.
 */
final class Patterns {

    private Patterns() { }

    static final int MATCHES = 0;
    static final int REPLACE = 1;
    static final int TOKENIZE = 2;
    static final int ANALYZE = 3;

    private static final byte[] FN = Namespaces.FN.getBytes(StandardCharsets.UTF_8);

    static void register(Library l) {
        l.add("fn:matches(xs:string?, xs:string) as xs:boolean", Builtin.PURE, new Site(MATCHES, 2));
        l.add("fn:matches(xs:string?, xs:string, xs:string) as xs:boolean", Builtin.PURE, new Site(MATCHES, 3));
        l.add("fn:replace(xs:string?, xs:string, xs:string) as xs:string", Builtin.PURE, new Site(REPLACE, 3));
        l.add("fn:replace(xs:string?, xs:string, xs:string, xs:string) as xs:string", Builtin.PURE, new Site(REPLACE, 4));
        l.add("fn:tokenize(xs:string?, xs:string) as xs:string*", Builtin.PURE, new Site(TOKENIZE, 2));
        l.add("fn:tokenize(xs:string?, xs:string, xs:string) as xs:string*", Builtin.PURE, new Site(TOKENIZE, 3));
        l.add("fn:analyze-string(xs:string?, xs:string) as element()", 0, new Site(ANALYZE, 2));
        l.add("fn:analyze-string(xs:string?, xs:string, xs:string) as element()", 0, new Site(ANALYZE, 3));
    }

    /**
     * The function {@code b} as called with {@code args}: when it reads a pattern and its pattern, flags and replacement
     * are constants, a function with them compiled now; otherwise {@code b}, with a call site of its own.
     */
    static Builtin site(Compiler k, Builtin b, Code[] args) {
        if (!(b.impl instanceof Site generic)) return b;
        int f = generic.fn;
        int flagsAt = f == REPLACE ? 3 : 2;
        String pattern = constant(args, 1);
        String flags = args.length > flagsAt ? constant(args, flagsAt) : "";
        String replacement = f == REPLACE ? constant(args, 2) : null;
        Site s = new Site(f, args.length);
        if (pattern != null && flags != null) {
            Object compiled = k.literals.computeIfAbsent(List.of(pattern, flags), key -> literal(k, pattern, flags));
            if (compiled instanceof Regex r) {
                s.regex = r;
                if (replacement != null) {
                    try {
                        s.replacement = Replacement.parse(replacement, flags.indexOf('q') >= 0, r.groupCount());
                    } catch (RegexError e) {
                        s.error = e;
                    }
                }
            } else {
                s.error = (RegexError) compiled;
            }
        }
        return b.with(s);
    }

    /** The pattern compiled into the program's literal patterns, or its error; a limit it passes ends the build. */
    private static Object literal(Compiler k, String pattern, String flags) {
        try {
            return k.regexes.literal(pattern, flags, Dialect.XPATH, units -> k.checkBuild());
        } catch (RegexError e) {
            if (e.kind() == RegexError.Kind.LIMIT) throw new Limit("LIMIT-REGEX", "a regular expression passes a limit: " + e.getMessage());
            return e;
        }
    }

    /** The string of argument {@code i} when it is a constant string; null otherwise. */
    private static String constant(Code[] args, int i) {
        if (args[i] instanceof Compiler.Const c && c.value instanceof StringValue v) return v.stringValue();
        return null;
    }

    /** What one call site keeps for a run: the pattern and flags it compiled last, and the pattern. */
    private record Last(String pattern, String flags, Regex regex) { }

    /** One call site of one of the four functions, with its pattern when it is a constant. */
    static final class Site implements Builtin.Impl {
        final int fn;
        final int arity;
        Regex regex;
        RegexError error;
        Replacement replacement;

        Site(int fn, int arity) {
            this.fn = fn;
            this.arity = arity;
        }

        @Override
        public Sequence call(Ctx c, Sequence[] a, int at) {
            if (error != null) throw raise(error, at);
            Regex r = regex != null ? regex : computed(c, str(a[1]), arity > (fn == REPLACE ? 3 : 2) ? str(a[fn == REPLACE ? 3 : 2]) : "", at);
            String in = str(a[0]);
            if (fn == MATCHES) return BooleanValue.of(r.matches(in, c.run.regexRun()));
            if (r.matchesEmpty()) throw Errors.dynamic("FORX0003", "the pattern matches the zero-length string", at);
            return switch (fn) {
                case REPLACE -> replace(in, r, replacement != null ? replacement : replacement(c, a, r, at), c);
                case TOKENIZE -> tokenize(in, r, c);
                default -> analyze(in, r, c);
            };
        }

        /** The pattern of a call that computes it: the one this site compiled last in this run, if the same. */
        private Regex computed(Ctx c, String pattern, String flags, int at) {
            if (c.run.site(this) instanceof Last l && l.pattern.equals(pattern) && l.flags.equals(flags)) return l.regex;
            Regex r;
            try {
                r = c.run.regexes().computed(pattern, flags, Dialect.XPATH, c.run);
            } catch (RegexError e) {
                throw raise(e, at);
            }
            c.run.site(this, new Last(pattern, flags, r));
            return r;
        }

        private static Replacement replacement(Ctx c, Sequence[] a, Regex r, int at) {
            String text = str(a[2]);
            String flags = a.length > 3 ? str(a[3]) : "";
            Strings.work(c, text.length());
            try {
                return Replacement.parse(text, flags.indexOf('q') >= 0, r.groupCount());
            } catch (RegexError e) {
                throw raise(e, at);
            }
        }
    }

    /** The error of the specifications for {@code e}; a limit of the pattern is the run's LIMIT-REGEX. */
    static RuntimeException raise(RegexError e, int at) {
        return switch (e.kind()) {
            case FLAGS -> Errors.dynamic("FORX0001", "invalid regular expression flags: " + e.getMessage(), at);
            case SYNTAX -> Errors.dynamic("FORX0002", "invalid regular expression: " + e.getMessage(), at);
            case REPLACEMENT -> Errors.dynamic("FORX0004", "invalid replacement string: " + e.getMessage(), at);
            case LIMIT -> new Limit("LIMIT-REGEX", "a regular expression passes a limit: " + e.getMessage());
        };
    }

    /** {@code fn:replace}: each match replaced by the replacement, with its groups where it names them. */
    private static Sequence replace(String in, Regex r, Replacement rep, Ctx c) {
        Scan s = r.scan(in, rep.usesGroups(), c.run.regexRun());
        StringBuilder b = null;
        int last = 0;
        while (s.next()) {
            if (b == null) b = new StringBuilder(in.length() + 16);
            b.append(in, last, s.start());
            for (int p = 0, n = rep.parts(); p < n; p++) {
                int g = rep.group(p);
                if (g < 0) {
                    b.append(rep.text(p));
                } else if (s.start(g) >= 0) {
                    b.append(in, s.start(g), s.end(g));
                }
            }
            last = s.end();
            if (b.length() > Integer.MAX_VALUE / 4) c.run.chargeBuilt(Long.MAX_VALUE);
        }
        if (b == null) return string(in, c);
        b.append(in, last, in.length());
        Strings.work(c, b.length());
        return string(b.toString(), c);
    }

    /** {@code fn:tokenize}: the parts of the input between the matches. */
    private static Sequence tokenize(String in, Regex r, Ctx c) {
        if (in.isEmpty()) return Items.EMPTY;
        Scan s = r.scan(in, false, c.run.regexRun());
        Item[] out = new Item[16];
        int n = 0;
        int last = 0;
        while (true) {
            boolean more = s.next();
            int to = more ? s.start() : in.length();
            if (n == out.length) out = Arrays.copyOf(out, n + (n >> 1));
            // the token's string and value, and its slot in the result
            c.run.chargeBuilt(56 + 2L * (to - last));
            out[n++] = StringValue.of(in.substring(last, to));
            if (!more) return Items.wrap(out, 0, n);
            last = s.end();
        }
    }

    /**
     * {@code fn:analyze-string}: a new element {@code fn:analyze-string-result} with an {@code fn:match} for each match,
     * its groups as nested {@code fn:group} elements numbered by {@code nr}, and an {@code fn:non-match} for each part
     * between them. Its base URI is the static base URI.
     */
    private static Sequence analyze(String in, Regex r, Ctx c) {
        XmlRuntime rt = c.env.xml();
        TreeWriter w = TreeWriter.fresh(rt, rt.names().snapshot(), 16, c.run.xmlMeter());
        int prefix = w.prefix(new byte[] {'f', 'n'}, 0, 2);
        int result = name(w, "analyze-string-result");
        int match = name(w, "match");
        int nonMatch = name(w, "non-match");
        int group = name(w, "group");
        int nr = w.name(FN, 0, 0, new byte[] {'n', 'r'}, 0, 2);
        w.startElement(result, prefix, 0);
        w.namespace(prefix, w.uri(FN, 0, FN.length));
        boolean groups = r.groupCount() > 0;
        Scan s = r.scan(in, groups, c.run.regexRun());
        int last = 0;
        int[] open = new int[r.groupCount() + 1];
        int[] ends = new int[r.groupCount() + 1];
        while (s.next()) {
            if (s.start() > last) element(w, nonMatch, prefix, in, last, s.start(), c);
            c.run.tick();
            w.startElement(match, prefix, 0);
            if (groups) groups(w, group, nr, prefix, in, s, r, open, ends, c);
            else text(w, in, s.start(), s.end());
            w.endElement();
            last = s.end();
        }
        if (in.length() > last) element(w, nonMatch, prefix, in, last, in.length(), c);
        w.endElement();
        Tree t = w.finish(c.env.staticBaseUri());
        return NodeItem.of(t, 0);
    }

    private static int name(TreeWriter w, String local) {
        byte[] l = local.getBytes(StandardCharsets.US_ASCII);
        return w.name(FN, 0, FN.length, l, 0, l.length);
    }

    private static void element(TreeWriter w, int name, int prefix, String in, int from, int to, Ctx c) {
        c.run.tick();
        w.startElement(name, prefix, 0);
        text(w, in, from, to);
        w.endElement();
    }

    private static void text(TreeWriter w, String in, int from, int to) {
        if (to <= from) return;
        byte[] b = in.substring(from, to).getBytes(StandardCharsets.UTF_8);
        w.text(b, 0, b.length, 0, false);
    }

    /**
     * The content of the current match: its text, with each group that took part, inside the group it stands in, as an
     * {@code fn:group} element. A group whose text lies outside the group it stands in, or before a group written already
     * (as a group of an earlier iteration may), is written as text only. Walks the groups in order without recursion:
     * {@code open} holds the groups entered, innermost last, and {@code ends} where each ends.
     */
    private static void groups(TreeWriter w, int group, int nr, int prefix, String in, Scan s, Regex r, int[] open,
                               int[] ends, Ctx c) {
        int depth = 0;
        int pos = s.start();
        open[0] = 0;
        ends[0] = s.end();
        for (int g = 1; g <= r.groupCount(); g++) {
            int gs = s.start(g);
            int ge = s.end(g);
            if (gs < 0) continue;
            int parent = r.groupParent(g);
            if (!isOpen(open, depth, parent)) continue;
            // close the groups before this one in the group it stands in
            while (open[depth] != parent) {
                text(w, in, pos, Math.max(pos, ends[depth]));
                pos = Math.max(pos, ends[depth]);
                w.endElement();
                depth--;
            }
            if (gs < pos || ge > ends[depth]) continue;
            text(w, in, pos, gs);
            pos = gs;
            c.run.tick();
            w.startElement(group, prefix, 0);
            byte[] v = Integer.toString(g).getBytes(StandardCharsets.US_ASCII);
            w.attribute(nr, 0, v, 0, v.length, 0);
            open[++depth] = g;
            ends[depth] = ge;
        }
        while (depth > 0) {
            text(w, in, pos, Math.max(pos, ends[depth]));
            pos = Math.max(pos, ends[depth]);
            w.endElement();
            depth--;
        }
        text(w, in, pos, s.end());
    }

    /** Whether {@code g} is one of the groups open, 0 standing for the match itself. */
    private static boolean isOpen(int[] open, int depth, int g) {
        for (int i = depth; i >= 0; i--) if (open[i] == g) return true;
        return false;
    }
}
