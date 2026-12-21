package dev.rail8.xslt.types;

import static dev.rail8.xslt.types.SimpleType.ASSERTION;
import static dev.rail8.xslt.types.SimpleType.COLLAPSE;
import static dev.rail8.xslt.types.SimpleType.ENUMERATION;
import static dev.rail8.xslt.types.SimpleType.EXPLICIT_TIMEZONE;
import static dev.rail8.xslt.types.SimpleType.FACET_NAMES;
import static dev.rail8.xslt.types.SimpleType.FRACTION_DIGITS;
import static dev.rail8.xslt.types.SimpleType.LENGTH;
import static dev.rail8.xslt.types.SimpleType.MAX_EXCLUSIVE;
import static dev.rail8.xslt.types.SimpleType.MAX_INCLUSIVE;
import static dev.rail8.xslt.types.SimpleType.MAX_LENGTH;
import static dev.rail8.xslt.types.SimpleType.MIN_EXCLUSIVE;
import static dev.rail8.xslt.types.SimpleType.MIN_INCLUSIVE;
import static dev.rail8.xslt.types.SimpleType.MIN_LENGTH;
import static dev.rail8.xslt.types.SimpleType.OPTIONAL;
import static dev.rail8.xslt.types.SimpleType.PATTERN;
import static dev.rail8.xslt.types.SimpleType.PRESERVE;
import static dev.rail8.xslt.types.SimpleType.PROHIBITED;
import static dev.rail8.xslt.types.SimpleType.REPLACE;
import static dev.rail8.xslt.types.SimpleType.REQUIRED;
import static dev.rail8.xslt.types.SimpleType.TOTAL_DIGITS;
import static dev.rail8.xslt.types.SimpleType.WHITE_SPACE;

import dev.rail8.xslt.regex.Dialect;
import dev.rail8.xslt.regex.Meter;
import dev.rail8.xslt.regex.Regex;
import dev.rail8.xslt.regex.RegexError;
import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.schema.XsdVersion;
import dev.rail8.xslt.types.SimpleType.Draft;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.BuiltInType.Variety;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The simple types of XML Schema 1.0 and 1.1 (Part 2, Datatypes): the built-in ones, the ones a schema derives from
 * them by restriction, list and union, and the check of a literal against any of them. Every method is thread-safe;
 * the types it gives are immutable and may be shared.
 *
 * <p>The rules a broken type or literal breaks are named by the codes of the specification, for example
 * {@code cos-applicable-facets} for a facet its base does not allow, or {@code cvc-pattern-valid} for a literal no
 * pattern matches.
 */
public final class SimpleTypes {

    /** The derivation methods {@link #validlyDerived} may be told are blocked, as bits. */
    public static final int EXTENSION = 1;
    public static final int RESTRICTION = 2;
    public static final int LIST = 4;
    public static final int UNION = 8;

    private static final int BOUNDS = 1 << MAX_INCLUSIVE | 1 << MAX_EXCLUSIVE | 1 << MIN_EXCLUSIVE | 1 << MIN_INCLUSIVE;
    private static final int LENGTHS = 1 << LENGTH | 1 << MIN_LENGTH | 1 << MAX_LENGTH;
    private static final int PATTERN_ENUMERATION_ASSERTION = 1 << PATTERN | 1 << ENUMERATION | 1 << ASSERTION;
    /** The facets each variety and primitive allows, as XML Schema 1.1 tabulates them. */
    private static final int FOR_UNIONS = PATTERN_ENUMERATION_ASSERTION;
    private static final int FOR_LENGTHS = LENGTHS | PATTERN_ENUMERATION_ASSERTION | 1 << WHITE_SPACE;
    private static final int FOR_BOOLEANS = 1 << PATTERN | 1 << WHITE_SPACE | 1 << ASSERTION;
    private static final int FOR_ORDERED = PATTERN_ENUMERATION_ASSERTION | 1 << WHITE_SPACE | BOUNDS;
    private static final int FOR_DECIMALS = FOR_ORDERED | 1 << TOTAL_DIGITS | 1 << FRACTION_DIGITS;
    private static final int FOR_DATES = FOR_ORDERED | 1 << EXPLICIT_TIMEZONE;
    /** The facets XML Schema 1.0 does not have. */
    private static final int ONLY_11 = 1 << ASSERTION | 1 << EXPLICIT_TIMEZONE;
    /** The facets a restriction may write more than once. */
    private static final int REPEATABLE = PATTERN_ENUMERATION_ASSERTION;

    private static final String[] WHITE_SPACES = {"preserve", "replace", "collapse"};
    private static final String[] TIMEZONES = {"optional", "required", "prohibited"};

    /** The prefixes of a literal that is no QName: none is bound. */
    private static final UnaryOperator<String> NO_NAMESPACES = p -> null;

    private static final SimpleType[] TYPES_10 = builtIns(XsdVersion.V1_0);
    private static final SimpleType[] TYPES_11 = builtIns(XsdVersion.V1_1);

    private SimpleTypes() { }

    // ------------------------------------------------------------------ built-in types

    /** The built-in type {@code t} of XML Schema 1.1; always the same object. */
    public static SimpleType builtIn(BuiltInType t) { return TYPES_11[t.ordinal()]; }

    /** The built-in type {@code t} with the lexical rules of {@code v}; always the same object for one version. */
    public static SimpleType builtIn(BuiltInType t, XsdVersion v) { return table(v)[t.ordinal()]; }

    private static SimpleType[] table(XsdVersion v) { return v == XsdVersion.V1_0 ? TYPES_10 : TYPES_11; }

    /** The built-in types of {@code v} by ordinal. Each type's base comes before it in {@link BuiltInType}. */
    private static SimpleType[] builtIns(XsdVersion v) {
        SimpleType[] types = new SimpleType[BuiltInType.values().length];
        for (BuiltInType t : BuiltInType.values()) {
            SimpleType base = t.base() == null ? null : types[t.base().ordinal()];
            Draft d = switch (t.variety()) {
                case COMPLEX, ANY_SIMPLE -> new Draft(t.variety(), base, v);
                case ATOMIC -> atomicBuiltIn(t, base, v);
                case LIST -> {
                    Draft l = new Draft(Variety.LIST, base, v);
                    l.item = types[t.itemType().ordinal()];
                    l.whiteSpace = COLLAPSE;
                    l.set(WHITE_SPACE, true);
                    l.minLength = 1;
                    l.set(MIN_LENGTH, false);
                    yield l;
                }
                case UNION -> {
                    Draft u = new Draft(Variety.UNION, base, v);
                    if (t == BuiltInType.NUMERIC) {
                        u.members = new SimpleType[] {types[BuiltInType.DOUBLE.ordinal()], types[BuiltInType.FLOAT.ordinal()],
                            types[BuiltInType.DECIMAL.ordinal()]};
                    }
                    yield u;
                }
            };
            d.builtIn = t;
            types[t.ordinal()] = new SimpleType(d);
        }
        return types;
    }

    /** A built-in atomic type: its base's facets and its own, none of which its value is checked against again. */
    private static Draft atomicBuiltIn(BuiltInType t, SimpleType base, XsdVersion v) {
        if (t == BuiltInType.ANY_ATOMIC_TYPE) return new Draft(Variety.ATOMIC, base, v);
        Draft d = Draft.restricting(base, v);
        d.kind = t;
        switch (t) {
            case STRING, UNTYPED_ATOMIC -> {
                d.whiteSpace = PRESERVE;
                d.set(WHITE_SPACE, false);
            }
            case NORMALIZED_STRING -> {
                d.whiteSpace = REPLACE;
                d.set(WHITE_SPACE, false);
            }
            case TOKEN -> {
                d.whiteSpace = COLLAPSE;
                d.set(WHITE_SPACE, false);
            }
            case INTEGER -> {
                d.fractionDigits = 0;
                d.set(FRACTION_DIGITS, true);
            }
            case DATE_TIME_STAMP -> {
                d.timezone = REQUIRED;
                d.set(EXPLICIT_TIMEZONE, true);
            }
            default -> {
                if (base.builtIn == BuiltInType.ANY_ATOMIC_TYPE) {
                    d.whiteSpace = COLLAPSE;
                    d.set(WHITE_SPACE, true);
                }
            }
        }
        if (t.min() != null) {
            d.minInclusive = IntegerValue.of(t.min(), t);
            d.minExclusive = null;
            d.set(MIN_INCLUSIVE, false);
        }
        if (t.max() != null) {
            d.maxInclusive = IntegerValue.of(t.max(), t);
            d.maxExclusive = null;
            d.set(MAX_INCLUSIVE, false);
        }
        d.checks = 0;
        return d;
    }

    /** Whether {@code name} names a built-in type of XML Schema 1.1, {@code xs:anyType} included. */
    public static boolean typeAvailable(QName name) {
        BuiltInType t = BuiltInType.named(name);
        return t != null && t != BuiltInType.UNTYPED && t != BuiltInType.UNTYPED_ATOMIC && t != BuiltInType.NUMERIC;
    }

    /** Whether {@code name} names a constraining facet of XML Schema 1.1. */
    public static boolean facetAvailable(QName name) { return kindOf(name) >= 0; }

    private static int kindOf(QName name) {
        if (!Namespaces.XS.equals(name.uri())) return -1;
        for (int k = 0; k < FACET_NAMES.length; k++) if (FACET_NAMES[k].equals(name.local())) return k;
        return -1;
    }

    // ------------------------------------------------------------------ restriction

    /**
     * The restriction of {@code base} by {@code facets}, under the rules of {@code v}. Its patterns are compiled by
     * {@code regexes}, the program's, which count their automata against the program's limit, charging {@code meter}.
     */
    public static SimpleType restrict(SimpleType base, List<Facet> facets, XsdVersion v, Regexes regexes, Meter meter)
            throws TypeProblem {
        base = inVersion(base, v);
        if (base.variety == Variety.COMPLEX || base.variety == Variety.ANY_SIMPLE || base.builtIn == BuiltInType.ANY_ATOMIC_TYPE) {
            throw new TypeProblem("cos-st-restricts", -1, base + " cannot be restricted");
        }
        int allowed = allowed(base, v);
        int[] kinds = new int[facets.size()];
        int written = 0;
        for (int i = 0; i < kinds.length; i++) {
            Facet f = facets.get(i);
            int k = kindOf(f.kind());
            if (k < 0) {
                throw new TypeProblem(v == XsdVersion.V1_0 ? "cos-applicable-facets" : "st-props-correct", f.where(),
                        f.kind().eqName() + " is no facet");
            }
            if ((allowed & 1 << k) == 0) {
                throw new TypeProblem("cos-applicable-facets", f.where(), FACET_NAMES[k] + " does not apply to " + describe(base));
            }
            if ((written & 1 << k & ~REPEATABLE) != 0) {
                throw new TypeProblem(v == XsdVersion.V1_0 ? "src-single-facet-value" : "src-simple-type", f.where(),
                        FACET_NAMES[k] + " is written twice");
            }
            written |= 1 << k;
            kinds[i] = k;
        }
        Draft d = Draft.restricting(base, v);
        d.written = facets;
        List<Regex> patterns = null;
        List<Object> values = null;
        List<Facet> assertions = null;
        RegexRun run = null;
        for (int i = 0; i < kinds.length; i++) {
            Facet f = facets.get(i);
            int k = kinds[i];
            switch (k) {
                case LENGTH -> {
                    long n = count(f, false);
                    if (base.has(LENGTH) && n != base.length) throw restriction(f, k, base);
                    d.length = n;
                }
                case MIN_LENGTH -> {
                    long n = count(f, false);
                    if (base.has(MIN_LENGTH) && (n < base.minLength || base.isFixed(k) && n != base.minLength)) throw restriction(f, k, base);
                    d.minLength = n;
                }
                case MAX_LENGTH -> {
                    long n = count(f, false);
                    if (base.has(MAX_LENGTH) && (n > base.maxLength || base.isFixed(k) && n != base.maxLength)) throw restriction(f, k, base);
                    d.maxLength = n;
                }
                case TOTAL_DIGITS -> {
                    int n = (int) Math.min(count(f, true), Integer.MAX_VALUE);
                    if (base.has(k) && (n > base.totalDigits || base.isFixed(k) && n != base.totalDigits)) throw restriction(f, k, base);
                    d.totalDigits = n;
                }
                case FRACTION_DIGITS -> {
                    int n = (int) Math.min(count(f, false), Integer.MAX_VALUE);
                    if (base.has(k) && (n > base.fractionDigits || base.isFixed(k) && n != base.fractionDigits)) {
                        throw restriction(f, k, base);
                    }
                    d.fractionDigits = n;
                }
                case WHITE_SPACE -> {
                    int ws = word(f, WHITE_SPACES);
                    if (base.has(k) && (ws < base.whiteSpace || base.isFixed(k) && ws != base.whiteSpace)) throw restriction(f, k, base);
                    d.whiteSpace = ws;
                }
                case EXPLICIT_TIMEZONE -> {
                    int tz = word(f, TIMEZONES);
                    if (base.has(k) && (base.timezone != OPTIONAL && tz != base.timezone || base.isFixed(k) && tz != base.timezone)) {
                        throw new TypeProblem("timezone-valid-restriction", f.where(), "explicitTimezone cannot widen that of " + base);
                    }
                    d.timezone = tz;
                }
                case MAX_INCLUSIVE, MAX_EXCLUSIVE, MIN_EXCLUSIVE, MIN_INCLUSIVE -> bound(d, base, f, k);
                case PATTERN -> {
                    if (patterns == null) patterns = new ArrayList<>();
                    patterns.add(pattern(f, v, regexes, meter));
                }
                case ENUMERATION -> {
                    if (values == null) values = new ArrayList<>();
                    if (run == null) run = new RegexRun(regexes.limits(), meter);
                    try {
                        values.add(value(base, f.lexical(), f.ns(), run));
                    } catch (TypeProblem p) {
                        throw new TypeProblem("enumeration-valid-restriction", f.where(), "an enumeration value is not of " + base);
                    }
                }
                case ASSERTION -> {
                    if (assertions == null) assertions = new ArrayList<>();
                    assertions.add(f);
                }
                default -> throw new IllegalStateException("facet kind " + k);
            }
            d.set(k, f.fixed());
        }
        if (patterns != null) {
            d.patterns = Arrays.copyOf(base.patterns, base.patterns.length + 1);
            d.patterns[base.patterns.length] = patterns.toArray(Regex[]::new);
        }
        if (values != null) d.enumeration = new Enumeration(values.toArray());
        if (assertions != null) {
            d.assertions = Arrays.copyOf(base.assertions, base.assertions.length + assertions.size());
            for (int i = 0; i < assertions.size(); i++) d.assertions[base.assertions.length + i] = assertions.get(i);
        }
        consistent(d, base, written);
        return new SimpleType(d);
    }

    /** The facets a restriction of {@code base} may write under {@code v}. */
    private static int allowed(SimpleType base, XsdVersion v) {
        int allowed = switch (base.variety) {
            case LIST -> FOR_LENGTHS;
            case UNION -> FOR_UNIONS;
            default -> switch (base.kind.primitive()) {
                case BOOLEAN -> FOR_BOOLEANS;
                case DECIMAL -> FOR_DECIMALS;
                case FLOAT, DOUBLE, DURATION -> FOR_ORDERED;
                case DATE_TIME, DATE, TIME, G_YEAR_MONTH, G_YEAR, G_MONTH_DAY, G_DAY, G_MONTH -> FOR_DATES;
                default -> FOR_LENGTHS;
            };
        };
        return v == XsdVersion.V1_0 ? allowed & ~ONLY_11 : allowed;
    }

    private static String describe(SimpleType base) {
        return base.variety == Variety.ATOMIC ? base.kind.primitive().toString() : "a " + base.variety.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static TypeProblem restriction(Facet f, int kind, SimpleType base) {
        return new TypeProblem(FACET_NAMES[kind] + "-valid-restriction", f.where(), FACET_NAMES[kind] + " does not restrict that of " + base);
    }

    /** A facet's value that counts: a non-negative integer, or a positive one. Too large for a long, it is the largest one. */
    private static long count(Facet f, boolean positive) throws TypeProblem {
        BuiltInType t = positive ? BuiltInType.POSITIVE_INTEGER : BuiltInType.NON_NEGATIVE_INTEGER;
        try {
            IntegerValue n = (IntegerValue) AtomicValue.parse(t, f.lexical(), NO_NAMESPACES);
            return n.isLong() ? n.longValue() : Long.MAX_VALUE;
        } catch (XdmError e) {
            throw new TypeProblem("cvc-datatype-valid", f.where(), "the value of " + f.kind().local() + " is not a " + t);
        }
    }

    /** The index of a facet's value among {@code words}. */
    private static int word(Facet f, String[] words) throws TypeProblem {
        String w = XmlChars.collapse(f.lexical());
        for (int i = 0; i < words.length; i++) if (words[i].equals(w)) return i;
        throw new TypeProblem("cvc-datatype-valid", f.where(), "the value of " + f.kind().local() + " is none of " + String.join(", ", words));
    }

    /**
     * Reads a bound into {@code d}: a value of the base's primitive that meets its digits and timezone and keeps within
     * its bounds. A new upper bound replaces the base's upper bounds of both kinds; a lower bound, its lower bounds.
     */
    private static void bound(Draft d, SimpleType base, Facet f, int k) throws TypeProblem {
        AtomicValue b;
        try {
            b = read(base.kind, normalize(f.lexical(), base.whiteSpace), namespaces(base.kind, f.ns()), d.version);
        } catch (XdmError e) {
            throw restriction(f, k, base);
        }
        if (digitsAndTimezoneBroken(base, b) != null) throw restriction(f, k, base);
        // a bound breaks its base only where the order says so: one that is incomparable with a base's bound is allowed
        boolean broken = switch (k) {
            case MAX_INCLUSIVE -> is(b, base.maxInclusive, 1, 1) || is(b, base.maxExclusive, 1, 0) || is(b, base.minInclusive, -1, -1)
                    || is(b, base.minExclusive, -1, 0);
            case MAX_EXCLUSIVE -> is(b, base.maxExclusive, 1, 1) || is(b, base.maxInclusive, 1, 1) || is(b, base.minInclusive, -1, 0)
                    || is(b, base.minExclusive, -1, 0);
            case MIN_EXCLUSIVE -> is(b, base.minExclusive, -1, -1) || is(b, base.minInclusive, -1, -1) || is(b, base.maxInclusive, 1, 0)
                    || is(b, base.maxExclusive, 1, 0);
            default -> is(b, base.minInclusive, -1, -1) || is(b, base.minExclusive, -1, 0) || is(b, base.maxInclusive, 1, 1)
                    || is(b, base.maxExclusive, 1, 0);
        };
        AtomicValue sameKind = switch (k) {
            case MAX_INCLUSIVE -> base.maxInclusive;
            case MAX_EXCLUSIVE -> base.maxExclusive;
            case MIN_EXCLUSIVE -> base.minExclusive;
            default -> base.minInclusive;
        };
        if (broken || base.isFixed(k) && sameKind != null && Values.compare(b, sameKind) != 0) throw restriction(f, k, base);
        switch (k) {
            case MAX_INCLUSIVE, MAX_EXCLUSIVE -> {
                d.maxInclusive = k == MAX_INCLUSIVE ? b : null;
                d.maxExclusive = k == MAX_EXCLUSIVE ? b : null;
                d.present &= ~(1 << MAX_INCLUSIVE | 1 << MAX_EXCLUSIVE);
            }
            default -> {
                d.minInclusive = k == MIN_INCLUSIVE ? b : null;
                d.minExclusive = k == MIN_EXCLUSIVE ? b : null;
                d.present &= ~(1 << MIN_INCLUSIVE | 1 << MIN_EXCLUSIVE);
            }
        }
    }

    /** Whether {@code limit} is there and {@code v} compares to it as {@code c1} or {@code c2}. */
    private static boolean is(AtomicValue v, AtomicValue limit, int c1, int c2) {
        if (limit == null) return false;
        int c = Values.compare(v, limit);
        return c == c1 || c == c2;
    }

    private static boolean atMost(AtomicValue v, AtomicValue limit) {
        int c = Values.compare(v, limit);
        return c == 0 || c == -1;
    }

    private static boolean atLeast(AtomicValue v, AtomicValue limit) {
        int c = Values.compare(v, limit);
        return c == 0 || c == 1;
    }

    private static boolean below(AtomicValue v, AtomicValue limit) { return limit == null || Values.compare(v, limit) == -1; }

    private static boolean above(AtomicValue v, AtomicValue limit) { return limit == null || Values.compare(v, limit) == 1; }

    private static Regex pattern(Facet f, XsdVersion v, Regexes regexes, Meter meter) throws TypeProblem {
        try {
            return regexes.literal(f.lexical(), "", v == XsdVersion.V1_0 ? Dialect.XSD10 : Dialect.XSD11, meter);
        } catch (RegexError e) {
            throw new TypeProblem("src-pattern-value", f.where(), "the pattern is no regular expression: " + e.getMessage());
        }
    }

    /**
     * The rules between the facets of one type, after every facet of the restriction of {@code base} is read. A
     * minLength or maxLength equal to the base's counts as one from an earlier step, which may go with a length.
     */
    private static void consistent(Draft d, SimpleType base, int written) throws TypeProblem {
        if (d.has(LENGTH)) {
            boolean minEarlier = base.has(MIN_LENGTH) && base.minLength == d.minLength;
            boolean maxEarlier = base.has(MAX_LENGTH) && base.maxLength == d.maxLength;
            if (d.has(MIN_LENGTH) && (d.minLength > d.length || !minEarlier) || d.has(MAX_LENGTH) && (d.maxLength < d.length || !maxEarlier)) {
                throw new TypeProblem("length-minLength-maxLength", -1, "length goes with minLength or maxLength only from an earlier step");
            }
        }
        if (d.has(MIN_LENGTH) && d.has(MAX_LENGTH) && d.minLength > d.maxLength) {
            throw new TypeProblem("minLength-less-than-equal-to-maxLength", -1, "minLength is above maxLength");
        }
        if ((written & (1 << MAX_INCLUSIVE | 1 << MAX_EXCLUSIVE)) == (1 << MAX_INCLUSIVE | 1 << MAX_EXCLUSIVE)) {
            throw new TypeProblem("maxInclusive-maxExclusive", -1, "maxInclusive and maxExclusive are written together");
        }
        if ((written & (1 << MIN_INCLUSIVE | 1 << MIN_EXCLUSIVE)) == (1 << MIN_INCLUSIVE | 1 << MIN_EXCLUSIVE)) {
            throw new TypeProblem("minInclusive-minExclusive", -1, "minInclusive and minExclusive are written together");
        }
        if (above(d.minInclusive, d.maxInclusive, 1)) {
            throw new TypeProblem("minInclusive-less-than-equal-to-maxInclusive", -1, "minInclusive is above maxInclusive");
        }
        if (above(d.minExclusive, d.maxExclusive, 1)) {
            throw new TypeProblem("minExclusive-less-than-equal-to-maxExclusive", -1, "minExclusive is above maxExclusive");
        }
        if (above(d.minExclusive, d.maxInclusive, 0)) {
            throw new TypeProblem("minExclusive-less-than-maxInclusive", -1, "minExclusive is not below maxInclusive");
        }
        if (above(d.minInclusive, d.maxExclusive, 0)) {
            throw new TypeProblem("minInclusive-less-than-maxExclusive", -1, "minInclusive is not below maxExclusive");
        }
        if (d.has(TOTAL_DIGITS) && d.has(FRACTION_DIGITS) && d.fractionDigits > d.totalDigits) {
            throw new TypeProblem("fractionDigits-totalDigits", -1, "fractionDigits is above totalDigits");
        }
    }

    /** Whether both bounds are there and {@code low} compares to {@code high} as {@code from} or above. */
    private static boolean above(AtomicValue low, AtomicValue high, int from) {
        if (low == null || high == null) return false;
        int c = Values.compare(low, high);
        return c != Values.INCOMPARABLE && c >= from;
    }

    // ------------------------------------------------------------------ lists and unions

    /** The list of {@code item}: an atomic type, or a union of no list, under the rules of {@code v}. */
    public static SimpleType list(SimpleType item, XsdVersion v) throws TypeProblem {
        item = inVersion(item, v);
        if (!listable(item)) {
            throw new TypeProblem(v == XsdVersion.V1_0 ? "cos-list-of-atomic" : "cos-st-restricts", -1, item + " cannot be a list's item");
        }
        Draft d = new Draft(Variety.LIST, builtIn(BuiltInType.ANY_SIMPLE_TYPE, v), v);
        d.item = item;
        d.whiteSpace = COLLAPSE;
        d.set(WHITE_SPACE, true);
        return new SimpleType(d);
    }

    private static boolean listable(SimpleType t) {
        if (special(t)) return false;
        if (t.variety == Variety.LIST) return false;
        if (t.variety == Variety.UNION) for (SimpleType m : t.members) if (!listable(m)) return false;
        return true;
    }

    private static boolean special(SimpleType t) {
        return t.variety == Variety.COMPLEX || t.variety == Variety.ANY_SIMPLE || t.builtIn == BuiltInType.ANY_ATOMIC_TYPE;
    }

    /**
     * The union of {@code members}, in order, under the rules of {@code v}. Under 1.0 a member that is a union is
     * replaced by its own members.
     */
    public static SimpleType union(List<SimpleType> members, XsdVersion v) throws TypeProblem {
        List<SimpleType> flat = new ArrayList<>(members.size());
        for (SimpleType m : members) {
            m = inVersion(m, v);
            if (special(m)) throw new TypeProblem("cos-st-restricts", -1, m + " cannot be a union's member");
            if (v == XsdVersion.V1_0 && m.variety == Variety.UNION) flat.addAll(Arrays.asList(m.members));
            else flat.add(m);
        }
        Draft d = new Draft(Variety.UNION, builtIn(BuiltInType.ANY_SIMPLE_TYPE, v), v);
        d.members = flat.toArray(SimpleType[]::new);
        return new SimpleType(d);
    }

    /** {@code t}, or the same built-in type with the rules of {@code v}. */
    private static SimpleType inVersion(SimpleType t, XsdVersion v) {
        return t.builtIn != null && t.version != v ? builtIn(t.builtIn, v) : t;
    }

    // ------------------------------------------------------------------ values

    /**
     * The value of {@code lexical} in {@code t}: an atomic value of its nearest built-in type, or for a list an
     * immutable list of them; {@code xs:untypedAtomic} for {@code xs:anySimpleType} and {@code xs:anyAtomicType}.
     * {@code ns} resolves the prefixes of a QName or NOTATION, the default namespace as the prefix {@code ""}; null
     * when none is in scope. {@code run} is the run's regex context: the pattern facets are matched under its limits
     * and charged to its meter, whose LIMIT or cancellation error passes through. A problem names the rule the literal
     * breaks and no facet place.
     */
    public static Object value(SimpleType t, String lexical, NamespaceLookup ns, RegexRun run) throws TypeProblem {
        return switch (t.variety) {
            case ATOMIC -> atomic(t, lexical, ns, run);
            case LIST -> list(t, lexical, ns, run);
            case UNION -> union(t, lexical, ns, run);
            default -> StringValue.untyped(lexical);
        };
    }

    private static AtomicValue atomic(SimpleType t, String lexical, NamespaceLookup ns, RegexRun run) throws TypeProblem {
        if (t.kind == null) return StringValue.untyped(lexical);
        AtomicValue v;
        try {
            v = read(t, lexical, ns);
        } catch (XdmError e) {
            throw new TypeProblem("cvc-datatype-valid", -1, "the literal is not a value of " + t, e);
        }
        checkFacets(t, v, lexical, run);
        return v;
    }

    /**
     * The value of {@code lexical} in the atomic type {@code t} before its own facets. The built-in type's reading
     * applies its whiteSpace itself, so the literal is normalized here only when {@code t} has a stronger one.
     */
    private static AtomicValue read(SimpleType t, String lexical, NamespaceLookup ns) {
        String s = t.whiteSpace == TYPES_11[t.kind.ordinal()].whiteSpace ? lexical : normalize(lexical, t.whiteSpace);
        return read(t.kind, s, namespaces(t.kind, ns), t.version);
    }

    /** Checks the value of {@code lexical} against the facets of the atomic type {@code t}, its patterns last. */
    private static void checkFacets(SimpleType t, AtomicValue v, String lexical, RegexRun run) throws TypeProblem {
        if (t.checks != 0) check(t, v);
        if (t.patterns.length != 0) patterns(t, normalize(lexical, t.whiteSpace), run);
    }

    private static List<Object> list(SimpleType t, String lexical, NamespaceLookup ns, RegexRun run) throws TypeProblem {
        Object[] values = null;
        int n = 0;
        int end = lexical.length();
        int from = 0;
        while (from < end) {
            if (XmlChars.isSpace(lexical.charAt(from))) {
                from++;
                continue;
            }
            int to = from + 1;
            while (to < end && !XmlChars.isSpace(lexical.charAt(to))) to++;
            if (values == null) values = new Object[4];
            else if (n == values.length) values = Arrays.copyOf(values, n * 2);
            values[n++] = value(t.item, lexical.substring(from, to), ns, run);
            from = to;
        }
        List<Object> items = n == 0 ? List.of() : List.of(n == values.length ? values : Arrays.copyOf(values, n));
        if (t.checks != 0) {
            if (t.has(LENGTH) && n != t.length) throw facet(t, "cvc-length-valid");
            if (t.has(MIN_LENGTH) && n < t.minLength) throw facet(t, "cvc-minLength-valid");
            if (t.has(MAX_LENGTH) && n > t.maxLength) throw facet(t, "cvc-maxLength-valid");
            if (t.enumeration != null && !t.enumeration.contains(items)) throw facet(t, "cvc-enumeration-valid");
        }
        if (t.patterns.length != 0) patterns(t, XmlChars.collapse(lexical), run);
        return items;
    }

    private static Object union(SimpleType t, String lexical, NamespaceLookup ns, RegexRun run) throws TypeProblem {
        for (SimpleType m : t.members) {
            Object v;
            try {
                v = value(m, lexical, ns, run);
            } catch (TypeProblem p) {
                continue;
            }
            if (t.patterns.length != 0) patterns(t, normalize(lexical, whiteSpace(m, lexical, ns, run)), run);
            if (t.enumeration != null && !t.enumeration.contains(v)) throw facet(t, "cvc-enumeration-valid");
            return v;
        }
        throw invalid(t);
    }

    /** The whiteSpace of the member of a union that reads {@code lexical}, which {@code m} reads. */
    private static int whiteSpace(SimpleType m, String lexical, NamespaceLookup ns, RegexRun run) {
        if (m.variety != Variety.UNION) return m.variety == Variety.LIST ? COLLAPSE : m.whiteSpace;
        for (SimpleType inner : m.members) {
            try {
                value(inner, lexical, ns, run);
                return whiteSpace(inner, lexical, ns, run);
            } catch (TypeProblem p) {
                // the next member
            }
        }
        return COLLAPSE;
    }

    private static String normalize(String s, int whiteSpace) {
        return switch (whiteSpace) {
            case PRESERVE -> s;
            case REPLACE -> XmlChars.replace(s);
            default -> XmlChars.collapse(s);
        };
    }

    /** Checks that one pattern of each step matches {@code s}. */
    private static void patterns(SimpleType t, String s, RegexRun run) throws TypeProblem {
        for (Regex[] step : t.patterns) {
            boolean any = false;
            for (int i = 0; i < step.length && !any; i++) any = step[i].matches(s, run);
            if (!any) throw facet(t, "cvc-pattern-valid");
        }
    }

    /** The value of {@code s} in {@code kind} under the lexical rules of {@code v}; the error of XPath's cast when it is none. */
    private static AtomicValue read(BuiltInType kind, String s, UnaryOperator<String> ns, XsdVersion v) {
        AtomicValue value = AtomicValue.parse(kind, s, ns);
        if (v == XsdVersion.V1_0 && !in10(value, s)) throw XdmError.of("FORG0001", "not a value of " + kind + " in XML Schema 1.0");
        return value;
    }

    /** Whether a value of XML Schema 1.1 is also one of 1.0, which has no year zero and no "+INF". */
    private static boolean in10(AtomicValue value, String s) {
        return switch (value.type().primitive()) {
            case DATE_TIME, DATE, G_YEAR_MONTH, G_YEAR -> ((DateTimeValue) value).year() != 0;
            case DOUBLE, FLOAT -> !"+INF".equals(XmlChars.trim(s));
            default -> true;
        };
    }

    private static UnaryOperator<String> namespaces(BuiltInType kind, NamespaceLookup ns) {
        BuiltInType p = kind.primitive();
        if (ns == null || p != BuiltInType.QNAME && p != BuiltInType.NOTATION) return NO_NAMESPACES;
        return ns::uri;
    }

    /** Checks an atomic value against the facets of {@code t} that its lexical rules do not enforce. */
    private static void check(SimpleType t, AtomicValue v) throws TypeProblem {
        int c = t.checks;
        if ((c & LENGTHS) != 0) {
            long n = Values.length(v);
            if (n >= 0) {
                if (t.has(LENGTH) && n != t.length) throw facet(t, "cvc-length-valid");
                if (t.has(MIN_LENGTH) && n < t.minLength) throw facet(t, "cvc-minLength-valid");
                if (t.has(MAX_LENGTH) && n > t.maxLength) throw facet(t, "cvc-maxLength-valid");
            }
        }
        if ((c & BOUNDS) != 0) {
            if (t.maxInclusive != null && !atMost(v, t.maxInclusive)) throw facet(t, "cvc-maxInclusive-valid");
            if (t.maxExclusive != null && !below(v, t.maxExclusive)) throw facet(t, "cvc-maxExclusive-valid");
            if (t.minExclusive != null && !above(v, t.minExclusive)) throw facet(t, "cvc-minExclusive-valid");
            if (t.minInclusive != null && !atLeast(v, t.minInclusive)) throw facet(t, "cvc-minInclusive-valid");
        }
        if ((c & (1 << TOTAL_DIGITS | 1 << FRACTION_DIGITS | 1 << EXPLICIT_TIMEZONE)) != 0) {
            String broken = digitsAndTimezoneBroken(t, v);
            if (broken != null) throw facet(t, broken);
        }
        if (t.enumeration != null && !t.enumeration.contains(v)) throw facet(t, "cvc-enumeration-valid");
    }

    /** The rule of totalDigits, fractionDigits or explicitTimezone that {@code v} breaks in {@code t}; null when none. */
    private static String digitsAndTimezoneBroken(SimpleType t, AtomicValue v) {
        if (t.has(TOTAL_DIGITS) && Values.totalDigits(v) > t.totalDigits) return "cvc-totalDigits-valid";
        if (t.has(FRACTION_DIGITS) && Values.fractionDigits(v) > t.fractionDigits) return "cvc-fractionDigits-valid";
        if (t.has(EXPLICIT_TIMEZONE) && t.timezone != OPTIONAL) {
            boolean zoned = ((DateTimeValue) v).hasTimezone();
            if (t.timezone == REQUIRED ? !zoned : t.timezone == PROHIBITED && zoned) return "cvc-explicitTimezone-valid";
        }
        return null;
    }

    private static TypeProblem invalid(SimpleType t) {
        return new TypeProblem("cvc-datatype-valid", -1, "the literal is not a value of " + t);
    }

    private static TypeProblem facet(SimpleType t, String code) {
        return new TypeProblem(code, -1, "the value breaks a facet of " + t);
    }

    // ------------------------------------------------------------------ casts

    /**
     * XPath's cast of {@code v} to {@code t}, an atomic, list or union type, after the caller has cast it to the
     * primitive type of {@code t} (for a union, to that of one of its members). A string or {@code xs:untypedAtomic}
     * value, or one of a type derived from {@code xs:string}, is cast as the literal it is, as {@link #cast(SimpleType,
     * String, NamespaceLookup, RegexRun)} casts it. Any other value keeps its value and takes the nearest built-in type of
     * {@code t}; an {@code xs:decimal} cast to an integer type loses its fraction. Cast to a union, a value whose type
     * is a built-in member of it stays as it is; otherwise it takes the first member of its primitive it casts to.
     * FORG0001 when the result breaks a facet of {@code t}, its patterns matched against the result's canonical form
     * under {@code run}, the run's regex context, whose LIMIT or cancellation error passes through.
     */
    public static Object cast(SimpleType t, AtomicValue v, NamespaceLookup ns, RegexRun run) {
        BuiltInType p = v.type().primitive();
        if (p == BuiltInType.STRING || p == BuiltInType.UNTYPED_ATOMIC) return cast(t, v.stringValue(), ns, run);
        return switch (t.variety) {
            case ATOMIC -> castAtomic(t, v, run);
            case UNION -> castUnion(t, v, run);
            default -> throw XdmError.of("XPTY0004", "only a string casts to " + t);
        };
    }

    /**
     * XPath's cast of the literal {@code lexical} to {@code t}: its value in {@code t}, as {@link #value} reads it.
     * {@code ns} resolves the prefix of a QName and is null when none is in scope. The error of the literal's reading:
     * FORG0001 when it is not of {@code t}, FODT0001 or FODT0002 when a date or duration is too large, FONS0004 when a
     * prefix is unbound. The patterns are matched under {@code run}, as {@link #value} matches them.
     */
    public static Object cast(SimpleType t, String lexical, NamespaceLookup ns, RegexRun run) {
        try {
            if (t.variety != Variety.ATOMIC || t.kind == null) return value(t, lexical, ns, run);
            AtomicValue v = read(t, lexical, ns);
            checkFacets(t, v, lexical, run);
            return v;
        } catch (TypeProblem p) {
            if (p.getCause() instanceof XdmError e) throw e;
            throw XdmError.of("FORG0001", p.getMessage());
        }
    }

    private static AtomicValue castAtomic(SimpleType t, AtomicValue v, RegexRun run) {
        if (t.kind == null) return v;
        if (t.kind.primitive() != v.type().primitive()) throw new IllegalArgumentException(v.type() + " is not of the primitive of " + t);
        AtomicValue r = v.type() == t.kind ? v : relabel(t.kind, v);
        if (t.version == XsdVersion.V1_0 && !in10(r, r.stringValue())) throw XdmError.of("FORG0001", "not a value of " + t + " in XML Schema 1.0");
        try {
            if (t.checks != 0) check(t, r);
            if (t.patterns.length != 0) patterns(t, r.stringValue(), run);
        } catch (TypeProblem p) {
            throw XdmError.of("FORG0001", p.getMessage());
        }
        return r;
    }

    /** {@code v} as a value of {@code kind}, a built-in type of its primitive. */
    private static AtomicValue relabel(BuiltInType kind, AtomicValue v) {
        if (v instanceof DurationValue d) {
            return switch (kind) {
                case DAY_TIME_DURATION -> DurationValue.of(0, d.seconds(), d.nanos(), kind);
                case YEAR_MONTH_DURATION -> DurationValue.of(d.months(), 0, 0, kind);
                default -> DurationValue.of(d.months(), d.seconds(), d.nanos(), kind);
            };
        }
        if (v instanceof DateTimeValue d) {
            if (kind == BuiltInType.DATE_TIME_STAMP && !d.hasTimezone()) throw XdmError.of("FORG0001", "an xs:dateTimeStamp has a timezone");
            return DateTimeValue.of(kind, d.year(), d.month(), d.day(), d.hour(), d.minute(), d.second(), d.nano(), d.timezone());
        }
        if (kind.primitive() != BuiltInType.DECIMAL) return AtomicValue.parse(kind, v.stringValue(), NO_NAMESPACES);
        if (kind == BuiltInType.DECIMAL) return DecimalValue.of(((IntegerValue) v).decimalValue());
        IntegerValue i = v instanceof IntegerValue n ? n : IntegerValue.of(Charges.whole(((DecimalValue) v).value()));
        return i.isLong() ? IntegerValue.of(i.longValue(), kind) : IntegerValue.of(i.bigValue(), kind);
    }

    private static Object castUnion(SimpleType t, AtomicValue v, RegexRun run) {
        Object r = null;
        for (SimpleType m : t.members) {
            if (m.builtIn != null && m.variety == Variety.ATOMIC && v.type().derivesFrom(m.builtIn)) {
                r = v;
                break;
            }
        }
        for (int i = 0; r == null && i < t.members.length; i++) {
            SimpleType m = t.members[i];
            boolean samePrimitive = m.variety == Variety.UNION || m.kind != null && m.kind.primitive() == v.type().primitive();
            if (!samePrimitive) continue;
            try {
                r = cast(m, v, null, run);
            } catch (XdmError e) {
                // the next member
            }
        }
        if (r == null) throw XdmError.of("FORG0001", "no member of " + t + " takes the value");
        if (t.enumeration != null && !t.enumeration.contains(r)) throw XdmError.of("FORG0001", "the value breaks a facet of " + t);
        try {
            if (t.patterns.length != 0) patterns(t, ((AtomicValue) r).stringValue(), run);
        } catch (TypeProblem p) {
            throw XdmError.of("FORG0001", p.getMessage());
        }
        return r;
    }

    // ------------------------------------------------------------------ derivation

    /**
     * Whether {@code d} is validly derived from {@code b} (Type Derivation OK (Simple)) when the derivation methods in
     * {@code blockedMethods}, bits of {@link #EXTENSION}, {@link #RESTRICTION}, {@link #LIST} and {@link #UNION}, are
     * blocked. A type derives from its base chain, and from a union it is a member of; under XML Schema 1.1 only when
     * the union has no facets of its own. The {@code final} of the types between is the caller's to check.
     */
    public static boolean validlyDerived(SimpleType d, SimpleType b, int blockedMethods) {
        if (same(d, b)) return true;
        if ((blockedMethods & RESTRICTION) != 0) return false;
        for (SimpleType t = d.base; t != null; t = t.base) {
            if (same(t, b)) return true;
        }
        if (b.variety == Variety.UNION && (b.version == XsdVersion.V1_0 || b.present == 0)) {
            for (SimpleType m : b.members) if (validlyDerived(d, m, blockedMethods)) return true;
        }
        return false;
    }

    private static boolean same(SimpleType a, SimpleType b) {
        return a == b || a.builtIn != null && a.builtIn == b.builtIn;
    }
}
