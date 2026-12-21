package dev.rail8.xslt.run;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

import static dev.rail8.xslt.run.Builtin.CONTEXT;
import static dev.rail8.xslt.run.Builtin.FOCUS;
import static dev.rail8.xslt.run.Builtin.LAZY;
import static dev.rail8.xslt.run.Builtin.PURE;

/** The implementations of the built-in functions, and the table of every function's signature. */
final class Functions {

    private Functions() { }

    // ----- arguments

    /** An argument of type {@code xs:string?} as a string, "" for none. */
    static String str(Sequence s) {
        Item i = s.first();
        return i == null ? "" : ((AtomicValue) i).stringValue();
    }

    static AtomicValue atom(Sequence s) { return (AtomicValue) s.first(); }

    static long integer(Sequence s) {
        IntegerValue i = (IntegerValue) s.first();
        return i.isLong() ? i.longValue() : i.signum() * Long.MAX_VALUE;
    }

    static Sequence bool(boolean b) { return BooleanValue.of(b); }

    static Sequence opt(Item i) { return i == null ? Items.EMPTY : i; }

    /** The context item as a node: XPDY0002 when absent, XPTY0004 when it is not a node. */
    static NodeItem focusNode(Ctx c, int at) {
        if (c.item == null) throw Errors.noFocus(at);
        if (!(c.item instanceof NodeItem n)) throw Errors.type("XPTY0004", "the context item is not a node", at);
        return n;
    }

    /** An optional node argument, or the context node when the function's arity has none. */
    static NodeItem nodeArg(Ctx c, Sequence[] args, int at) {
        if (args.length == 0) return focusNode(c, at);
        return (NodeItem) args[0].first();
    }

    /**
     * The collation an argument names: an absolute URI, or one relative to the static base URI; FOCH0002 when the
     * engine has no collation of that name.
     */
    static Collation collation(Sequence s, Ctx c, int at) {
        String uri = str(s);
        Collation k = Collation.named(uri);
        if (k != null) return k;
        String base = c.env.staticBaseUri();
        if (base != null) {
            try {
                k = Collation.named(new java.net.URI(base).resolve(uri).toString());
            } catch (java.net.URISyntaxException | IllegalArgumentException e) {
                k = null;
            }
            if (k != null) return k;
        }
        throw Errors.dynamic("FOCH0002", "the collation " + uri + " is not supported", at);
    }

    static List<Item> list(Sequence s, Ctx c) {
        List<Item> out = new ArrayList<>();
        SequenceIterator it = s.iterate();
        for (Item i; (i = it.next()) != null; ) {
            c.run.tick();
            out.add(i);
        }
        c.run.chargeBuilt(16L * out.size());
        return out;
    }

    static Sequence string(String s, Ctx c) {
        c.run.chargeBuilt(40 + 2L * s.length());
        return StringValue.of(s);
    }

    // ----- the table

    static void register(Library l) {
        // accessors
        l.add("fn:node-name() as xs:QName?", FOCUS, (c, a, at) -> nodeName(focusNode(c, at)));
        l.add("fn:node-name(node()?) as xs:QName?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : nodeName((NodeItem) a[0].first()));
        l.add("fn:nilled() as xs:boolean?", FOCUS, (c, a, at) -> nilled(focusNode(c, at)));
        l.add("fn:nilled(node()?) as xs:boolean?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : nilled((NodeItem) a[0].first()));
        l.add("fn:string() as xs:string", FOCUS, (c, a, at) -> {
            if (c.item == null) throw Errors.noFocus(at);
            return string(Values.string(c.item, at), c);
        });
        l.unary("fn:string(item()?) as xs:string", PURE, (c, a, at) -> a.isEmpty() ? StringValue.EMPTY : string(Values.string(a.first(), at), c));
        l.add("fn:data() as xs:anyAtomicType*", FOCUS, (c, a, at) -> {
            if (c.item == null) throw Errors.noFocus(at);
            return c.hold(Values.atomize(c.item.iterate(), at));
        });
        l.add("fn:data(item()*) as xs:anyAtomicType*", PURE | LAZY, (c, a, at) -> c.hold(Values.atomize(a[0].iterate(), at)));
        l.add("fn:base-uri() as xs:anyURI?", FOCUS, (c, a, at) -> baseUri(focusNode(c, at)));
        l.add("fn:base-uri(node()?) as xs:anyURI?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : baseUri((NodeItem) a[0].first()));
        l.add("fn:document-uri() as xs:anyURI?", FOCUS, (c, a, at) -> documentUri(focusNode(c, at)));
        l.add("fn:document-uri(node()?) as xs:anyURI?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : documentUri((NodeItem) a[0].first()));

        // errors and diagnostics
        l.add("fn:error() as none", 0, (c, a, at) -> {
            throw Errors.dynamic("FOER0000", "fn:error was called", at);
        });
        l.add("fn:error(xs:QName?) as none", 0, (c, a, at) -> {
            throw error(a[0], "fn:error was called", at);
        });
        l.add("fn:error(xs:QName?, xs:string) as none", 0, (c, a, at) -> {
            throw error(a[0], str(a[1]), at);
        });
        l.add("fn:error(xs:QName?, xs:string, item()*) as none", 0, (c, a, at) -> {
            throw error(a[0], str(a[1]), at);
        });
        l.add("fn:trace(item()*) as item()*", 0, (c, a, at) -> c.hold(a[0]));
        l.add("fn:trace(item()*, xs:string) as item()*", 0, (c, a, at) -> c.hold(a[0]));

        // numbers
        l.add("fn:abs(xs:numeric?) as xs:numeric?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : abs(atom(a[0])));
        l.add("fn:ceiling(xs:numeric?) as xs:numeric?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : rounded(atom(a[0]), RoundingMode.CEILING, 0));
        l.add("fn:floor(xs:numeric?) as xs:numeric?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : rounded(atom(a[0]), RoundingMode.FLOOR, 0));
        l.add("fn:round(xs:numeric?) as xs:numeric?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : rounded(atom(a[0]), null, 0));
        l.add("fn:round(xs:numeric?, xs:integer) as xs:numeric?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : rounded(atom(a[0]), null, precision(a[1])));
        l.add("fn:round-half-to-even(xs:numeric?) as xs:numeric?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : rounded(atom(a[0]), RoundingMode.HALF_EVEN, 0));
        l.add("fn:round-half-to-even(xs:numeric?, xs:integer) as xs:numeric?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : rounded(atom(a[0]), RoundingMode.HALF_EVEN, precision(a[1])));
        l.add("fn:number() as xs:double", FOCUS, (c, a, at) -> {
            if (c.item == null) throw Errors.noFocus(at);
            return number(Values.atomizeOne(c.item.iterate(), at));
        });
        l.add("fn:number(xs:anyAtomicType?) as xs:double", PURE, (c, a, at) -> number(atom(a[0])));
        l.add("math:pi() as xs:double", PURE, (c, a, at) -> DoubleValue.of(Math.PI));
        math(l, "exp", Math::exp);
        math(l, "exp10", x -> Math.pow(10, x));
        math(l, "log", Math::log);
        math(l, "log10", Math::log10);
        math(l, "sqrt", Math::sqrt);
        math(l, "sin", Math::sin);
        math(l, "cos", Math::cos);
        math(l, "tan", Math::tan);
        math(l, "asin", Math::asin);
        math(l, "acos", Math::acos);
        math(l, "atan", Math::atan);
        l.add("math:pow(xs:double?, xs:numeric) as xs:double?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : pow(atom(a[0]), atom(a[1])));
        l.add("math:atan2(xs:double, xs:double) as xs:double", PURE, (c, a, at) -> DoubleValue.of(Math.atan2(Arith.toDouble(atom(a[0])), Arith.toDouble(atom(a[1])))));
        Random.register(l);

        Strings.register(l);
        Seqs.register(l);
        Nodes2.register(l);
        Times.register(l);
        Formats.register(l);
        Higher.register(l);
    }

    private static void math(Library l, String name, java.util.function.DoubleUnaryOperator f) {
        l.add("math:" + name + "(xs:double?) as xs:double?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : DoubleValue.of(f.applyAsDouble(Arith.toDouble(atom(a[0])))));
    }

    private static Sequence pow(AtomicValue x, AtomicValue y) {
        double b = Arith.toDouble(x);
        double e = Arith.toDouble(y);
        if (b == 1 || b == -1 && Double.isInfinite(e)) return DoubleValue.of(1);
        return DoubleValue.of(Math.pow(b, e));
    }

    static XdmError error(Sequence code, String description, int at) {
        QName name = code.isEmpty() ? QName.of(Namespaces.ERR, "FOER0000") : ((QNameValue) code.first()).name();
        return new XdmError(name, description, at);
    }

    private static Sequence nodeName(NodeItem n) {
        QName q = n.name();
        if (n.kind() == NodeItem.NAMESPACE) {
            String p = n.namespacePrefix();
            return p.isEmpty() ? Items.EMPTY : QNameValue.of(new QName("", p, ""));
        }
        return q == null ? Items.EMPTY : QNameValue.of(q);
    }

    private static Sequence nilled(NodeItem n) {
        return n.kind() == NodeItem.ELEMENT ? BooleanValue.of((n.tree().kind[n.index()] & Tree.NILLED) != 0) : Items.EMPTY;
    }

    private static Sequence baseUri(NodeItem n) {
        int k = n.kind();
        if (k == NodeItem.ATTRIBUTE || k == NodeItem.TEXT || k == NodeItem.COMMENT || k == NodeItem.PI || k == NodeItem.NAMESPACE) {
            NodeItem p = n.parent();
            return p == null ? Items.EMPTY : baseUri(p);
        }
        String b = n.tree().baseUri;
        return b == null || b.isEmpty() ? Items.EMPTY : StringValue.uri(b);
    }

    private static Sequence documentUri(NodeItem n) {
        if (n.kind() != NodeItem.DOCUMENT) return Items.EMPTY;
        String s = n.tree().systemId;
        return s == null || s.isEmpty() ? Items.EMPTY : StringValue.uri(s);
    }

    static Sequence abs(AtomicValue v) {
        return switch (v) {
            case IntegerValue i -> i.signum() < 0 ? Arith.negate(i, true, -1) : Arith.promoteNumber(i);
            case DecimalValue d -> d.value().signum() < 0 ? DecimalValue.of(Arith.negate(d.value())) : d;
            case FloatValue f -> FloatValue.of(Math.abs(f.value()));
            case DoubleValue d -> DoubleValue.of(Math.abs(d.value()));
            default -> throw new IllegalStateException();
        };
    }

    private static int precision(Sequence p) {
        long n = integer(p);
        return (int) Math.max(-400, Math.min(400, n));
    }

    /** Rounds a number to {@code scale} digits after the point: {@code mode} null for half towards positive infinity. */
    static Sequence rounded(AtomicValue v, RoundingMode mode, int scale) {
        switch (v) {
            case IntegerValue i -> {
                if (scale >= 0) return Arith.promoteNumber(i);
                return IntegerValue.of(round(i.decimalValue(), mode, scale).toBigInteger());
            }
            case DecimalValue d -> {
                return DecimalValue.of(round(d.value(), mode, scale));
            }
            case DoubleValue d -> {
                double x = d.value();
                if (Double.isNaN(x) || Double.isInfinite(x) || x == 0) return d;
                double r = round(new BigDecimal(x), mode, scale).doubleValue();
                return DoubleValue.of(r == 0 && x < 0 ? -0.0 : r);
            }
            case FloatValue f -> {
                float x = f.value();
                if (Float.isNaN(x) || Float.isInfinite(x) || x == 0) return f;
                float r = round(new BigDecimal(x), mode, scale).floatValue();
                return FloatValue.of(r == 0 && x < 0 ? -0.0f : r);
            }
            default -> throw new IllegalStateException();
        }
    }

    private static BigDecimal round(BigDecimal x, RoundingMode mode, int scale) {
        long bits = dev.rail8.xslt.xdm.Charges.bits(x);
        long to = mode == null ? scale + 1L : scale;
        long shift = Math.abs(to - x.scale());
        long result = bits + dev.rail8.xslt.xdm.Charges.tenBits(Math.max(to - x.scale(), 0)) + 1;
        if (result + dev.rail8.xslt.xdm.Charges.tenBits(shift) > dev.rail8.xslt.xdm.Charges.SMALL_BITS) dev.rail8.xslt.xdm.Charges.charge(dev.rail8.xslt.xdm.Charges.scaling(bits, shift)
                + dev.rail8.xslt.xdm.Charges.quotient(bits, dev.rail8.xslt.xdm.Charges.tenBits(shift)),
                result + dev.rail8.xslt.xdm.Charges.tenBits(Math.abs(to)));
        if (mode != null) return x.setScale(scale, mode);
        BigDecimal half = BigDecimal.ONE.movePointLeft(scale).divide(BigDecimal.valueOf(2));
        return x.add(half).setScale(scale, RoundingMode.FLOOR);
    }

    static DoubleValue number(AtomicValue v) {
        if (v == null) return DoubleValue.NaN;
        return dev.rail8.xslt.xdm.Compatibility.number(v);
    }

    /** {@code fn:concat}. */
    static Sequence concat(Ctx c, Sequence[] a, int at) {
        StringBuilder b = new StringBuilder();
        for (Sequence s : a) b.append(str(s));
        return string(b.toString(), c);
    }

    /** Iterates an array's members. */
    static Iterator<Sequence> members(ArrayItem a) { return a.members(); }

    static Sequence ofList(List<? extends Item> items, Ctx c) {
        c.run.chargeBuilt(16L * items.size());
        return Items.of(items);
    }

    static boolean isNaN(AtomicValue v) { return Values.isNaN(v); }

    static MapItem map(Sequence s) { return (MapItem) s.first(); }

    static ArrayItem array(Sequence s) { return (ArrayItem) s.first(); }

    static FunctionItem function(Sequence s) { return (FunctionItem) s.first(); }

    static DurationValue duration(Sequence s) { return (DurationValue) s.first(); }

    static DateTimeValue dateTime(Sequence s) { return (DateTimeValue) s.first(); }

    static Sequence whitespace(String s, Ctx c) { return string(XmlChars.collapse(s), c); }

    static String lower(String s) { return s.toLowerCase(Locale.ROOT); }

    static BuiltInType type(String local) { return BuiltInType.named(local); }
}
