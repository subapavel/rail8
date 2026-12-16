package dev.rail8.xslt.ser;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * The json output method: one item as JSON text. Maps and arrays are laid out on one line when they are short and
 * flat, otherwise one member per line, two spaces per level; numbers avoid exponential notation unless very large or
 * small; a node is written as the string of its serialization with the json-node-output-method.
 */
final class Json {

    private static final int LINE = 80;
    private static final int INDENT = 2;

    private final Run run;
    private final Out out;
    private final boolean indent;
    private final boolean allowDuplicates;
    private final String nodeMethod;
    private final Map<Integer, String> map;
    private final Normalizer.Form form;
    private final BiFunction<NodeItem, String, String> nested;

    private int level;
    private boolean first = true;
    private boolean afterKey;
    private final List<Boolean> oneLiners = new ArrayList<>();

    Json(Run run, Params p, Out out, BiFunction<NodeItem, String, String> nested) {
        this.run = run;
        this.out = out;
        this.indent = Boolean.TRUE.equals(p.indent());
        this.allowDuplicates = p.allowDuplicateNames();
        this.nodeMethod = p.jsonNodeOutputMethod() == null ? "xml" : p.jsonNodeOutputMethod();
        this.map = p.characterMap();
        this.form = Markup.form(p.normalizationForm());
        this.nested = nested;
    }

    void write(SequenceIterator it) {
        Item i = it.next();
        if (i == null) {
            out.ascii(NULL);
            return;
        }
        if (it.next() != null) throw XdmError.of("SERE0023", "the json method cannot write a sequence of two or more items");
        item(i);
    }

    private static final byte[] NULL = {'n', 'u', 'l', 'l'};

    private void item(Item i) {
        run.tick();
        switch (i) {
            case AtomicValue v -> atomic(v);
            case MapItem m -> map(m);
            case ArrayItem a -> array(a);
            case NodeItem n -> {
                comma(false);
                string(nested.apply(n, nodeMethod).strip());
            }
            default -> throw XdmError.of("SERE0021", "the json method cannot write a function item");
        }
    }

    private void member(Sequence s) {
        SequenceIterator it = s.iterate();
        Item i = it.next();
        if (i == null) {
            comma(false);
            out.ascii(NULL);
            return;
        }
        if (it.next() != null) throw XdmError.of("SERE0023", "the json method cannot write a sequence of two or more items as one value");
        item(i);
    }

    private void map(MapItem m) {
        boolean one = !indent || oneLiner(m);
        open('{', one);
        Set<String> keys = allowDuplicates ? null : new HashSet<>();
        for (SequenceIterator k = m.keys(); ; ) {
            AtomicValue key = (AtomicValue) k.next();
            if (key == null) break;
            String s = key.stringValue();
            if (keys != null && !keys.add(s)) {
                throw XdmError.of("SERE0022", "the key \"" + s + "\" occurs more than once in a JSON object");
            }
            comma(false);
            out.ascii('"');
            escaped(s);
            out.ascii('"');
            out.ascii(':');
            if (indent && !one) out.ascii(' ');
            afterKey = true;
            member(m.get(key));
        }
        close('}');
    }

    private void array(ArrayItem a) {
        boolean one = !indent || oneLiner(a);
        open('[', one);
        for (Iterator<Sequence> m = a.members(); m.hasNext(); ) member(m.next());
        close(']');
    }

    private static boolean oneLiner(ArrayItem a) {
        if (a.size() < 2) return true;
        int total = 0;
        for (Iterator<Sequence> m = a.members(); m.hasNext(); ) {
            if (!(m.next() instanceof AtomicValue v)) return false;
            total += v.stringValue().length() + 1;
            if (total > LINE) return false;
        }
        return true;
    }

    private static boolean oneLiner(MapItem m) {
        if (m.size() < 2) return true;
        long total = 0;
        for (SequenceIterator k = m.keys(); ; ) {
            AtomicValue key = (AtomicValue) k.next();
            if (key == null) return true;
            Sequence value = m.get(key);
            if (value instanceof AtomicValue v) {
                total += key.stringValue().length() + v.stringValue().length() + 4;
            } else if (value.iterate().next() == null) {
                total += key.stringValue().length() + 6;
            } else {
                return false;
            }
            if (total > LINE) return false;
        }
    }

    private void open(char bracket, boolean one) {
        comma(true);
        oneLiners.add(one);
        out.ascii(bracket);
        first = true;
        if (indent && one) out.ascii(' ');
        level++;
    }

    private void close(char bracket) {
        boolean one = oneLiners.removeLast();
        level--;
        if (indent) {
            if (one) out.ascii(' ');
            else newline(level);
        }
        out.ascii(bracket);
        first = false;
    }

    private void comma(boolean opening) {
        boolean wasFirst = first;
        boolean one = !oneLiners.isEmpty() && oneLiners.getLast();
        boolean indenting = indent && level != 0 && !one;
        if (first) {
            first = false;
        } else if (!afterKey) {
            out.ascii(',');
            if (one && indent) out.ascii(' ');
        }
        if (wasFirst && afterKey) out.ascii(' ');
        else if (indenting && !afterKey) newline(level);
        afterKey = false;
    }

    private void newline(int at) {
        out.ascii('\n');
        out.spaces(INDENT * at);
    }

    private void atomic(AtomicValue v) {
        comma(false);
        BuiltInType t = v.type().primitive();
        if (t == BuiltInType.DECIMAL) {
            out.string(v.stringValue());
        } else if (t == BuiltInType.DOUBLE || t == BuiltInType.FLOAT) {
            out.string(number(v instanceof DoubleValue d ? d.value() : ((FloatValue) v).value()));
        } else if (t == BuiltInType.BOOLEAN) {
            out.string(v.stringValue());
        } else {
            string(v.stringValue());
        }
    }

    /** A double as a JSON number: plain notation unless its magnitude is 1e18 or more, or below 1e-18. */
    static String number(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw XdmError.of("SERE0020", "JSON has no way to write " + (Double.isNaN(d) ? "NaN" : "an infinity"));
        }
        if (d == 0) return Double.doubleToRawLongBits(d) < 0 ? "-0" : "0";
        double abs = Math.abs(d);
        if (abs >= 1e18 || abs < 1e-18) return DoubleValue.of(d).stringValue();
        return new BigDecimal(Double.toString(d)).stripTrailingZeros().toPlainString();
    }

    private void string(String s) {
        out.ascii('"');
        escaped(s);
        out.ascii('"');
    }

    /** Writes {@code s} escaped; characters the character map replaces are written as their strings. */
    private void escaped(String s) {
        if (map.isEmpty()) {
            plain(s);
            return;
        }
        int from = 0;
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            String r = map.get(c);
            if (r != null) {
                plain(s.substring(from, i));
                out.string(r);
                from = i + Character.charCount(c);
            }
            i += Character.charCount(c);
        }
        plain(s.substring(from));
    }

    private void plain(String s) {
        if (form != null) s = Normalizer.normalize(s, form);
        if (s.length() > 64) run.charge(s.length() >> 6);
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            switch (c) {
                case '"' -> two('"');
                case '\b' -> two('b');
                case '\f' -> two('f');
                case '\n' -> two('n');
                case '\r' -> two('r');
                case '\t' -> two('t');
                case '/' -> two('/');
                case '\\' -> two('\\');
                default -> {
                    if (c < 0x20 || c >= 0x7F && c <= 0x9F || c > 0x7F && !out.canEncode(c)) {
                        if (c > 0xFFFF) {
                            unit(Character.highSurrogate(c));
                            unit(Character.lowSurrogate(c));
                        } else {
                            unit(c);
                        }
                    } else {
                        out.codePoint(c);
                    }
                }
            }
        }
    }

    private void two(int c) {
        out.ascii('\\');
        out.ascii(c);
    }

    private static final byte[] HEX = "0123456789ABCDEF".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private void unit(int c) {
        out.ascii('\\');
        out.ascii('u');
        out.ascii(HEX[c >> 12 & 15]);
        out.ascii(HEX[c >> 8 & 15]);
        out.ascii(HEX[c >> 4 & 15]);
        out.ascii(HEX[c & 15]);
    }
}
