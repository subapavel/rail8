package dev.rail8.xslt.ser;

import dev.rail8.xslt.run.Fn;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The adaptive output method: each item in a form that shows its type. Strings in double quotes, booleans as
 * {@code true()}, doubles in exponential notation, other typed values as constructor calls, maps and arrays in their
 * constructor syntax, functions as {@code name#arity}; attribute and namespace nodes as {@code name="value"}, other
 * nodes with the xml method. Items are separated by the item-separator, a newline by default.
 */
final class Adaptive {

    private final Run run;
    private final Out out;
    private final String separator;
    private final Map<Integer, String> map;
    private final Consumer<NodeItem> node;

    Adaptive(Run run, Params p, Out out, Consumer<NodeItem> node) {
        this.run = run;
        this.out = out;
        this.separator = p.itemSeparator() == null ? "\n" : p.itemSeparator();
        this.map = p.characterMap();
        this.node = node;
    }

    void write(SequenceIterator it) {
        boolean first = true;
        for (Item i; (i = it.next()) != null; ) {
            if (!first) out.string(separator);
            first = false;
            item(i);
        }
    }

    private void item(Item i) {
        run.tick();
        switch (i) {
            case AtomicValue v -> atomic(v);
            case NodeItem n -> {
                switch (n.kind()) {
                    case NodeItem.ATTRIBUTE -> {
                        String prefix = n.name().prefix();
                        text(prefix.isEmpty() ? n.localName() : prefix + ":" + n.localName());
                        attributeValue(n.stringValue());
                    }
                    case NodeItem.NAMESPACE -> {
                        String prefix = n.localName();
                        out.string(prefix.isEmpty() ? "xmlns" : "xmlns:" + prefix);
                        attributeValue(n.stringValue());
                    }
                    default -> node.accept(n);
                }
            }
            case MapItem m -> {
                out.string("map{");
                boolean first = true;
                for (SequenceIterator k = m.keys(); ; ) {
                    AtomicValue key = (AtomicValue) k.next();
                    if (key == null) break;
                    if (!first) out.ascii(',');
                    first = false;
                    atomic(key);
                    out.ascii(':');
                    inner(m.get(key));
                }
                out.ascii('}');
            }
            case ArrayItem a -> {
                out.ascii('[');
                boolean first = true;
                for (Iterator<Sequence> m = a.members(); m.hasNext(); ) {
                    if (!first) out.ascii(',');
                    first = false;
                    inner(m.next());
                }
                out.ascii(']');
            }
            case FunctionItem f -> {
                text(functionName(Fn.nameOf(f)));
                out.ascii('#');
                out.string(Integer.toString(f.arity()));
            }
        }
    }

    /** A sequence inside a map or array: in parentheses unless it is exactly one item. */
    private void inner(Sequence s) {
        if (s instanceof Item i) {
            item(i);
            return;
        }
        SequenceIterator it = s.iterate();
        Item a = it.next();
        Item b = a == null ? null : it.next();
        if (a != null && b == null) {
            item(a);
            return;
        }
        out.ascii('(');
        if (a != null) {
            item(a);
            out.ascii(',');
            item(b);
            for (Item x; (x = it.next()) != null; ) {
                out.ascii(',');
                item(x);
            }
        }
        out.ascii(')');
    }

    static String functionName(QName q) {
        if (q == null) return "(anonymous-function)";
        String uri = q.uri();
        if (uri.equals(Namespaces.FN)) return "fn:" + q.local();
        if (uri.equals(Namespaces.MATH)) return "math:" + q.local();
        if (uri.equals(Namespaces.MAP)) return "map:" + q.local();
        if (uri.equals(Namespaces.ARRAY)) return "array:" + q.local();
        if (uri.equals(Namespaces.XS)) return "xs:" + q.local();
        return "Q{" + uri + "}" + q.local();
    }

    private void atomic(AtomicValue v) {
        BuiltInType t = v.type().primitive();
        switch (t) {
            case STRING, ANY_URI, UNTYPED_ATOMIC -> {
                out.ascii('"');
                String s = v.stringValue();
                if (s.length() > 64) run.charge(s.length() >> 6);
                for (int i = 0; i < s.length(); ) {
                    int c = s.codePointAt(i);
                    i += Character.charCount(c);
                    String r = map.get(c);
                    if (r != null) out.string(r);
                    else if (c == '"') out.ascii(QQ);
                    else character(c);
                }
                out.ascii('"');
            }
            case BOOLEAN -> out.string(((BooleanValue) v).value() ? "true()" : "false()");
            case DECIMAL -> out.string(v.stringValue());
            case DOUBLE -> out.string(exponential(((DoubleValue) v).value()));
            case DAY_TIME_DURATION, YEAR_MONTH_DURATION -> constructor("duration", v.stringValue());
            case QNAME, NOTATION -> {
                QName q = ((QNameValue) v).name();
                text("Q{" + q.uri() + "}" + q.local());
            }
            default -> constructor(t.local(), v.stringValue());
        }
    }

    private static final byte[] QQ = {'"', '"'};

    private void constructor(String type, String value) {
        out.string("xs:");
        out.string(type);
        out.string("(\"");
        text(value);
        out.string("\")");
    }

    /** A double as {@code 0.0##e0}: one digit before the point, at least one after, then the exponent. */
    static String exponential(double d) {
        if (Double.isNaN(d)) return "NaN";
        if (Double.isInfinite(d)) return d > 0 ? "INF" : "-INF";
        String sign = Double.doubleToRawLongBits(d) < 0 ? "-" : "";
        if (d == 0) return sign + "0.0e0";
        BigDecimal b = new BigDecimal(Double.toString(Math.abs(d))).stripTrailingZeros();
        String digits = b.unscaledValue().toString();
        int exponent = digits.length() - 1 - b.scale();
        String fraction = digits.length() == 1 ? "0" : digits.substring(1);
        return sign + digits.charAt(0) + "." + fraction + "e" + exponent;
    }

    private void attributeValue(String s) {
        out.string("=\"");
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            switch (c) {
                case '\r' -> out.string("&#xD;");
                case '\t' -> out.string("&#x9;");
                case '\n' -> out.string("&#xA;");
                case '&' -> out.string("&amp;");
                case '<' -> out.string("&lt;");
                case '>' -> out.string("&gt;");
                case '"' -> out.string("&quot;");
                default -> character(c);
            }
        }
        out.ascii('"');
    }

    private void text(String s) {
        if (out.unencodable(s) < 0) {
            out.string(s);
            return;
        }
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            character(c);
        }
    }

    /** A character as itself, or as a character reference when the encoding lacks it. */
    private void character(int c) {
        if (c < 0x80 || out.canEncode(c)) out.codePoint(c);
        else out.hexRef(c);
    }
}
