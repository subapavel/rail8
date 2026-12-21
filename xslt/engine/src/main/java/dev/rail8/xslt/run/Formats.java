package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;

import java.util.function.UnaryOperator;

import static dev.rail8.xslt.run.Functions.atom;
import static dev.rail8.xslt.run.Functions.str;

/**
 * The functions that write a value by a picture: {@code fn:format-integer}, {@code fn:format-number},
 * {@code fn:format-dateTime}, {@code fn:format-date} and {@code fn:format-time}. Each call site parses its picture once
 * and keeps it while the picture stays the same; {@code fn:format-number} reads the decimal formats of the place it is
 * called from, and the date functions resolve a calendar's prefix with the namespaces of that place.
 */
final class Formats {

    private Formats() { }

    static void register(Library l) {
        l.add("fn:format-integer(xs:integer?, xs:string) as xs:string", Builtin.PURE, new IntegerSite());
        l.add("fn:format-integer(xs:integer?, xs:string, xs:string?) as xs:string", Builtin.PURE, new IntegerSite());
        l.add("fn:format-number(xs:numeric?, xs:string) as xs:string", Builtin.PURE, new NumberSite(DecimalFormats.STANDARD, null));
        l.add("fn:format-number(xs:numeric?, xs:string, xs:string?) as xs:string", Builtin.PURE,
                new NumberSite(DecimalFormats.STANDARD, null));
        for (String t : new String[] {"dateTime", "date", "time"}) {
            l.add("fn:format-" + t + "(xs:" + t + "?, xs:string) as xs:string?", Builtin.PURE, new DateSite(null));
            l.add("fn:format-" + t + "(xs:" + t + "?, xs:string, xs:string?, xs:string?, xs:string?) as xs:string?", Builtin.PURE,
                    new DateSite(null));
        }
    }

    /** The function {@code b} with a call site of its own, bound to the static context of {@code k} where it reads one. */
    static Builtin site(Compiler k, Builtin b) {
        return switch (b.impl) {
            case IntegerSite s -> b.with(new IntegerSite());
            case NumberSite s -> b.with(new NumberSite(k.decimalFormats, k.namespaces));
            case DateSite s -> b.with(new DateSite(k.namespaces));
            case null, default -> b;
        };
    }

    /**
     * Reads the Unicode names, as a call of {@code b} with {@code args} compiles, when {@code b} writes integers by a
     * picture and that picture may count by name: a constant one that holds such a character, or any other.
     * {@code args} is null for a function item, whose picture no call shows.
     */
    static void readNames(Builtin b, Code[] args) {
        if (!(b.impl instanceof IntegerSite) && !(b.impl instanceof DateSite)) return;
        if (args != null && args.length > 1 && args[1] instanceof Compiler.Const k && k.value instanceof StringValue s) {
            Numbering.readNamesFor(s.value());
        } else {
            Numbering.readNames();
        }
    }

    /**
     * The picture a call site parsed last, with the decimal format it was parsed under (null for the others). A record's
     * fields are final, so a site that runs on several threads at once sees one whole or the one before it.
     */
    private record Last(String picture, Object format, Object parsed) { }

    private static Sequence string(String s, Ctx c) {
        Strings.work(c, s.length());
        return Functions.string(s, c);
    }

    private static String optional(Sequence[] a, int i) { return a.length > i && !a[i].isEmpty() ? str(a[i]) : null; }

    /** A call of {@code fn:format-integer}. */
    static final class IntegerSite implements Builtin.Impl {
        private Last last;

        @Override
        public Sequence call(Ctx c, Sequence[] a, int at) {
            if (a[0].isEmpty()) return StringValue.EMPTY;
            String picture = str(a[1]);
            Last l = last;
            Numbering.Picture p;
            if (l != null && l.picture.equals(picture)) {
                p = (Numbering.Picture) l.parsed;
            } else {
                p = Numbering.Picture.parse(picture, at);
                last = new Last(picture, null, p);
            }
            return string(p.format(((IntegerValue) atom(a[0])).bigValue(), optional(a, 2)), c);
        }
    }

    /** A call of {@code fn:format-number}, with the decimal formats and namespaces of its place. */
    static final class NumberSite implements Builtin.Impl {
        private final DecimalFormats formats;
        private final UnaryOperator<String> namespaces;
        private Last last;

        NumberSite(DecimalFormats formats, UnaryOperator<String> namespaces) {
            this.formats = formats;
            this.namespaces = namespaces;
        }

        @Override
        public Sequence call(Ctx c, Sequence[] a, int at) {
            DecimalFormats.Format f = formats.named(optional(a, 2), namespaces, at);
            String picture = str(a[1]);
            Last l = last;
            NumberPicture p;
            if (l != null && l.format == f && l.picture.equals(picture)) {
                p = (NumberPicture) l.parsed;
            } else {
                p = NumberPicture.parse(picture, f, at);
                last = new Last(picture, f, p);
            }
            AtomicValue v = a[0].isEmpty() ? null : atom(a[0]);
            return string(p.format(v), c);
        }
    }

    /** A call of one of the date formatting functions, with the namespaces of its place. */
    static final class DateSite implements Builtin.Impl {
        private final UnaryOperator<String> namespaces;
        private Last last;

        DateSite(UnaryOperator<String> namespaces) { this.namespaces = namespaces; }

        @Override
        public Sequence call(Ctx c, Sequence[] a, int at) {
            if (a[0].isEmpty()) return Items.EMPTY;
            String picture = str(a[1]);
            Last l = last;
            DatePicture p;
            if (l != null && l.picture.equals(picture)) {
                p = (DatePicture) l.parsed;
            } else {
                p = DatePicture.parse(picture, at);
                last = new Last(picture, null, p);
            }
            // a minimum width can make the string far longer than its picture: its padding is charged before it is built
            c.run.chargeBuilt(2L * p.widths);
            return string(p.format(Functions.dateTime(a[0]), optional(a, 2), optional(a, 3), optional(a, 4), namespaces, at), c);
        }
    }
}
