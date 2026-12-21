package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.IntegerToken;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Compatibility;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code xsl:number}: a text node holding a place marker, the numbers of {@code value} or the place of a node in its
 * tree by {@code level}, {@code count} and {@code from}, written by {@code format} and the other conversion attributes.
 *
 * <p>Numbering a node visits its preceding siblings (or, for {@code level="any"}, the nodes before it), one unit of fuel
 * each. When {@code count} and {@code from} hold no predicates, the run remembers the last node this instruction
 * numbered, and numbering a later sibling (or a later node) counts on from it: numbering every node of a list in order
 * visits each once.
 */
final class Number extends Inst {

    static final int SINGLE = 0, MULTIPLE = 1, ANY = 2;

    final Code value;
    final Code select;
    final int level;
    /** The count and from patterns; null for the defaults. */
    final dev.rail8.xslt.xsl.Pattern count;
    final dev.rail8.xslt.xsl.Pattern from;
    final Code format;
    final Code lang;
    final Code letterValue;
    final Code ordinal;
    final Code startAt;
    final Code groupingSeparator;
    final Code groupingSize;
    final boolean compat;
    /** Whether a node matches {@code count} and {@code from} alike on every call: then the run's last answer may be reused. */
    final boolean remember;
    /** The format prepared at compile when it and the attributes it needs are fixed and valid; null otherwise. */
    private final Numbering.Prepared prepared;

    Number(int at, Code value, Code select, int level, dev.rail8.xslt.xsl.Pattern count, dev.rail8.xslt.xsl.Pattern from,
            Code format, Code lang, Code letterValue, Code ordinal, Code startAt, Code groupingSeparator, Code groupingSize,
            boolean compat) {
        super(at);
        this.value = value;
        this.select = select;
        this.level = level;
        this.count = count;
        this.from = from;
        this.format = format;
        this.lang = lang;
        this.letterValue = letterValue;
        this.ordinal = ordinal;
        this.startAt = startAt;
        this.groupingSeparator = groupingSeparator;
        this.groupingSize = groupingSize;
        this.compat = compat;
        this.remember = fixed(count) && fixed(from);
        if (format != null) IntegerToken.readNames(constant(format) ? Avt.string(format, null) : null);
        Numbering.Prepared p = null;
        if (constant(format) && constant(ordinal) && constant(groupingSeparator) && constant(groupingSize)) {
            try {
                p = prepare(null);
            } catch (XdmError e) {
                // an attribute's error is raised when the instruction runs
            }
        }
        this.prepared = p;
    }

    private static boolean constant(Code c) { return c == null || c instanceof Avt a && a.isConstant(); }

    @Override
    void push(Ctx c, Emit out) {
        out.text(string(c));
    }

    String string(Ctx c) {
        List<Object> numbers = value != null ? values(c) : place(c);
        if (startAt != null) rebase(numbers, Avt.string(startAt, c).strip());
        String language = lang == null ? null : checked("lang", Avt.string(lang, c), at);
        if (letterValue != null) checked("letter-value", Avt.string(letterValue, c), at);
        Numbering.Prepared p = prepared != null ? prepared : prepare(c);
        c.run.charge(numbers.size());
        return Numbering.format(numbers, p, language, c.run::chargeBuilt);
    }

    /** The format and the conversion attributes it needs, in context {@code c}, or with none when all are fixed. */
    private Numbering.Prepared prepare(Ctx c) {
        String f = format == null ? "1" : Avt.string(format, c);
        boolean ord = false;
        String variant = null;
        if (ordinal != null) {
            String o = Avt.string(ordinal, c).strip();
            ord = !o.isEmpty() && !o.equals("no") && !o.equals("0") && !o.equals("false");
            if (ord && !o.equals("yes") && !o.equals("1") && !o.equals("true")) variant = o;
        }
        int separator = groupingSeparator == null ? -1 : character(Avt.string(groupingSeparator, c), at);
        int size = 0;
        if (groupingSize != null) {
            String s = checked("grouping-size", Avt.string(groupingSize, c), at);
            BigInteger b = new BigInteger(s.startsWith("+") ? s.substring(1) : s);
            size = b.signum() <= 0 ? 0 : b.bitLength() > 31 ? Integer.MAX_VALUE : b.intValue();
        }
        if (separator < 0) size = 0;
        return Numbering.Prepared.of(f, ord, variant, separator, size);
    }

    /** The one character {@code v} holds, the value of {@code grouping-separator}. */
    private static int character(String v, int at) {
        if (v.isEmpty() || v.codePointCount(0, v.length()) != 1) {
            throw XdmError.at("XTDE0030", "\"" + v + "\" is not one character, the value grouping-separator needs", at);
        }
        return v.codePointAt(0);
    }

    // ------------------------------------------------------------------ attribute values

    private static final Pattern START_AT = Pattern.compile("-?[0-9]+(\\s+-?[0-9]+)*");
    private static final Pattern INTEGER = Pattern.compile("[+-]?[0-9]+");
    private static final Pattern LANGUAGE = Pattern.compile("([a-zA-Z]{1,8}(-[a-zA-Z0-9]{1,8})*)?");

    /** Whether {@code v} may be the value of attribute {@code attr} of {@code xsl:number}. */
    static boolean valid(String attr, String v) {
        String s = v.strip();
        return switch (attr) {
            case "start-at" -> START_AT.matcher(s).matches();
            case "grouping-size" -> INTEGER.matcher(s).matches();
            case "letter-value" -> s.equals("alphabetic") || s.equals("traditional");
            case "lang" -> LANGUAGE.matcher(s).matches();
            default -> true;
        };
    }

    private static String checked(String attr, String v, int at) {
        if (!valid(attr, v)) throw XdmError.at("XTDE0030", "\"" + v + "\" is not a valid value of " + attr, at);
        return v.strip();
    }

    /** Re-bases each number by the integers of {@code start-at}: the nth by the nth, the rest by the last. */
    private void rebase(List<Object> numbers, String s) {
        checked("start-at", s, at);
        String[] parts = s.split("\\s+");
        for (int i = 0; i < numbers.size(); i++) {
            Object n = numbers.get(i);
            if (n instanceof String) continue;
            BigInteger by = new BigInteger(parts[Math.min(i, parts.length - 1)]).subtract(BigInteger.ONE);
            numbers.set(i, normal(big(n).add(by)));
        }
    }

    private static BigInteger big(Object n) { return n instanceof Long l ? BigInteger.valueOf(l) : (BigInteger) n; }

    private static Object normal(BigInteger b) { return b.bitLength() < 64 ? (Object) b.longValue() : b; }

    // ------------------------------------------------------------------ the value attribute

    /** The integers of {@code value}: each item rounded; with XSLT 1.0 behaviour the first only, and NaN in place of an error. */
    private List<Object> values(Ctx c) {
        List<Object> out = new ArrayList<>();
        SequenceIterator it = Values.atomize(value.iterate(c), at);
        for (Item i; (i = it.next()) != null; ) {
            c.run.tick();
            c.run.chargeBuilt(24);
            out.add(integer((AtomicValue) i));
            if (compat) break;
        }
        if (compat && out.isEmpty()) out.add("NaN");
        return out;
    }

    private Object integer(AtomicValue v) {
        if (v instanceof IntegerValue i) {
            if (i.signum() < 0 && !compat) throw XdmError.at("XTDE0980", "xsl:number cannot number " + i.stringValue(), at);
            return i.isLong() ? (Object) i.longValue() : i.bigValue();
        }
        if (v instanceof dev.rail8.xslt.xdm.DecimalValue d) {
            BigInteger r = d.value().add(new BigDecimal("0.5")).setScale(0, java.math.RoundingMode.FLOOR).toBigIntegerExact();
            if (r.signum() < 0 && !compat) throw XdmError.at("XTDE0980", "xsl:number cannot number " + v.stringValue(), at);
            return normal(r);
        }
        double d = Compatibility.number(v).value();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            if (compat) return "NaN";
            throw XdmError.at("XTDE0980", "xsl:number cannot number " + v.stringValue(), at);
        }
        double r = Math.floor(d + 0.5);
        if (r < 0 && !compat) throw XdmError.at("XTDE0980", "xsl:number cannot number " + v.stringValue(), at);
        return Math.abs(r) < 0x1p62 ? (Object) (long) r : normal(new BigDecimal(r).toBigInteger());
    }

    // ------------------------------------------------------------------ the place of a node

    private List<Object> place(Ctx c) {
        NodeItem s;
        if (select != null) {
            SequenceIterator it = select.iterate(c);
            Item first = it.next();
            if (!(first instanceof NodeItem n) || it.next() != null) {
                throw XdmError.at("XTTE1000", "the select expression of xsl:number gives no single node", at);
            }
            s = n;
        } else {
            if (!(c.item instanceof NodeItem n)) throw XdmError.at("XTTE0990", "xsl:number has no context node", at);
            s = n;
        }
        Ctx m = c.focus();
        List<Object> out = new ArrayList<>(2);
        switch (level) {
            case SINGLE -> {
                int depth = 0;
                for (NodeItem a = s; a != null; a = a.parent(), depth++) {
                    c.run.tick();
                    if (counts(m, a, s)) {
                        out.add(siblingNumber(c, m, a, s, depth));
                        break;
                    }
                    if (startsFrom(m, a)) break;
                }
            }
            case MULTIPLE -> {
                int depth = 0;
                for (NodeItem a = s; a != null; a = a.parent(), depth++) {
                    c.run.tick();
                    if (counts(m, a, s)) out.add(siblingNumber(c, m, a, s, depth));
                    if (startsFrom(m, a)) break;
                }
                java.util.Collections.reverse(out);
            }
            default -> {
                long n = anyNumber(c, m, s);
                if (n > 0) out.add(n);
            }
        }
        return out;
    }

    /** Whether {@code n} is counted when numbering {@code s}: it matches {@code count}, or is of the kind and name of {@code s}. */
    private boolean counts(Ctx m, NodeItem n, NodeItem s) {
        if (count != null) {
            m.current = n;
            return count.matches(m, n);
        }
        int k = n.kind();
        if (k != s.kind()) return false;
        if (k == NodeItem.ELEMENT && n.tree() == s.tree() && n.index() >= 0 && s.index() >= 0) {
            Tree t = n.tree();
            return (t.name[n.handle()] & 0xFFFFFF) == (t.name[s.handle()] & 0xFFFFFF);
        }
        return java.util.Objects.equals(n.name(), s.name());
    }

    /** Whether counting starts at {@code n}: it matches {@code from}, or it is the root of its tree. */
    private boolean startsFrom(Ctx m, NodeItem n) {
        if (n.parent() == null) return true;
        if (from == null) return false;
        m.current = n;
        return from.matches(m, n);
    }

    /** One plus the number of preceding siblings of {@code a} counted; {@code a} is {@code depth} levels above {@code s}. */
    private long siblingNumber(Ctx c, Ctx m, NodeItem a, NodeItem s, int depth) {
        int h = a.handle();
        if ((h & (Tree.ATTRIBUTE | Tree.NAMESPACE)) != 0 || a.index() < 0 || a.parent() == null) return 1;
        Tree t = a.tree();
        int p = t.parent[h];
        int j = p + 1;
        long n = 1;
        long sig = depth < LEVELS ? signature(s) : -1;
        Object[] memo = sig >= 0 ? remembered(c, depth) : null;
        if (memo != null && memo[0] == t && (long) memo[3] == sig && t.parent[(int) memo[1]] == p && (int) memo[1] < h) {
            j = t.end[(int) memo[1]];
            n = (long) memo[2] + 1;
        }
        for (; j < h; j = t.end[j]) {
            c.run.tick();
            if (counts(m, NodeItem.of(t, j), s)) n++;
        }
        if (sig >= 0) remember(c, depth, new Object[] {t, h, n, sig});
        return n;
    }

    /** The number of nodes counted from the last start before {@code s} up to {@code s}, for {@code level="any"}. */
    private long anyNumber(Ctx c, Ctx m, NodeItem s) {
        long n = 0;
        int h = s.handle();
        boolean leaf = (h & (Tree.ATTRIBUTE | Tree.NAMESPACE)) != 0;
        if (leaf || s.index() < 0) {
            c.run.tick();
            if (counts(m, s, s)) n++;
            if (s.index() < 0 || startsFrom(m, s)) return n;
        }
        Tree t = s.tree();
        int last = s.index();
        long sig = leaf ? -1 : signature(s);
        Object[] memo = sig >= 0 ? remembered(c, 0) : null;
        if (memo != null && memo[0] == t && (long) memo[3] == sig && (int) memo[1] < last) {
            long k = (long) memo[2];
            for (int j = (int) memo[1] + 1; j <= last; j++) {
                c.run.tick();
                NodeItem x = NodeItem.of(t, j);
                boolean counted = counts(m, x, s);
                if (startsFrom(m, x)) k = counted ? 1 : 0;
                else if (counted) k++;
            }
            remember(c, 0, new Object[] {t, last, k, sig});
            return k;
        }
        for (int j = last; j >= 0; j--) {
            c.run.tick();
            NodeItem x = NodeItem.of(t, j);
            if (counts(m, x, s)) n++;
            if (startsFrom(m, x)) break;
        }
        if (sig >= 0) remember(c, 0, new Object[] {t, last, n, sig});
        return n;
    }

    /** How many levels above the numbered node a remembered answer is kept for: one for each, up to this many. */
    private static final int LEVELS = 16;

    /** The last answer at {@code depth} levels above the numbered node: its tree, its index, its number and its signature. */
    private Object[] remembered(Ctx c, int depth) {
        Object[][] levels = XCtx.of(c).run.numbered.get(this);
        return levels == null ? null : levels[depth];
    }

    private void remember(Ctx c, int depth, Object[] answer) {
        XCtx.of(c).run.numbered.computeIfAbsent(this, k -> new Object[LEVELS][])[depth] = answer;
    }

    /**
     * What a remembered answer must share with numbering {@code s} to be reused: with {@code count}, nothing (0); by
     * default, the kind and, for an element, the name of {@code s}. Negative when no answer may be reused.
     */
    private long signature(NodeItem s) {
        if (!remember) return -1;
        if (count != null) return 0;
        int k = s.kind();
        if (k == NodeItem.ELEMENT) return s.index() < 0 ? -1 : ((long) k << 32) | (s.tree().name[s.handle()] & 0xFFFFFF);
        return k == NodeItem.TEXT || k == NodeItem.COMMENT || k == NodeItem.DOCUMENT ? (long) k << 32 : -1;
    }

    /** Whether {@code p} matches a node alike on every call: no pattern, or one without predicates or a starting expression. */
    private static boolean fixed(dev.rail8.xslt.xsl.Pattern p) {
        return switch (p) {
            case null -> true;
            case dev.rail8.xslt.xsl.Pattern.Path path -> {
                if (path.start == dev.rail8.xslt.xsl.Pattern.Path.EXPRESSION) yield false;
                for (dev.rail8.xslt.xsl.Pattern.Step st : path.steps) if (st.predicates.length > 0) yield false;
                yield true;
            }
            case dev.rail8.xslt.xsl.Pattern.Union u -> {
                for (dev.rail8.xslt.xsl.Pattern a : u.alternatives) if (!fixed(a)) yield false;
                yield true;
            }
            case dev.rail8.xslt.xsl.Pattern.Root r -> true;
            default -> false;
        };
    }
}
