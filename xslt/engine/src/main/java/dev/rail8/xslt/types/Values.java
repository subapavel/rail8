package dev.rail8.xslt.types;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BinaryValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.StringValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;

/**
 * The value spaces of XML Schema as its facets read them: the order of an ordered primitive, which is partial for
 * durations and for dates and times with and without a timezone; equality, which holds only within one primitive; the
 * length of a value; and the digits of a decimal. A value here is an atomic value or a list of them.
 */
final class Values {

    /** The result of {@link #compare} for two values neither of which is below the other. */
    static final int INCOMPARABLE = 2;

    /** Fourteen hours in seconds: the widest timezone offset. */
    private static final long FOURTEEN_HOURS = 14 * 3_600L;

    /** The four dateTimes XML Schema adds two durations to, to compare them. */
    private static final long[][] REFERENCES = {{1696, 9}, {1697, 2}, {1903, 3}, {1903, 7}};

    private Values() { }

    /**
     * -1, 0 or 1 as {@code a} is below, equal to or above {@code b} in the order of their primitive, or
     * {@link #INCOMPARABLE}. Both are of one ordered primitive.
     */
    static int compare(AtomicValue a, AtomicValue b) {
        return switch (a) {
            case IntegerValue i when b instanceof IntegerValue j -> Integer.signum(i.compareTo(j));
            case IntegerValue i -> decimals(decimal(i), decimal(b));
            case DecimalValue d -> decimals(d.value(), decimal(b));
            case DoubleValue d -> order(d.value(), number(b));
            case FloatValue f -> order(f.value(), number(b));
            case DurationValue d -> duration(d, (DurationValue) b);
            case DateTimeValue d -> dateTime(d, (DateTimeValue) b);
            default -> INCOMPARABLE;
        };
    }

    private static int decimals(BigDecimal x, BigDecimal y) {
        Charges.compare(x, y);
        return x.compareTo(y);
    }

    private static BigDecimal decimal(AtomicValue v) {
        return v instanceof IntegerValue i ? i.decimalValue() : ((DecimalValue) v).value();
    }

    private static double number(AtomicValue v) {
        return v instanceof DoubleValue d ? d.value() : ((FloatValue) v).value();
    }

    private static int order(double a, double b) {
        if (a < b) return -1;
        if (a > b) return 1;
        return a == b ? 0 : INCOMPARABLE;
    }

    /**
     * The order of durations: by months when their seconds agree, by seconds when their months agree, and otherwise the
     * order of the four reference dateTimes each is added to, when all four give the same answer, equal included.
     */
    private static int duration(DurationValue a, DurationValue b) {
        int bySeconds = Long.compare(a.seconds(), b.seconds());
        if (bySeconds == 0) bySeconds = Integer.compare(a.nanos(), b.nanos());
        if (a.months() == b.months()) return Integer.signum(bySeconds);
        if (bySeconds == 0) return Long.compare(a.months(), b.months()) < 0 ? -1 : 1;
        int result = INCOMPARABLE;
        for (long[] ref : REFERENCES) {
            int c = Long.compare(shifted(ref, a), shifted(ref, b));
            if (c == 0) c = Integer.compare(a.nanos(), b.nanos());
            c = Integer.signum(c);
            if (result != INCOMPARABLE && c != result) return INCOMPARABLE;
            result = c;
        }
        return result;
    }

    /** The seconds from the epoch of the reference date's first instant plus the duration. */
    private static long shifted(long[] ref, DurationValue d) {
        long month = ref[0] * 12 + ref[1] - 1 + d.months();
        long year = Math.floorDiv(month, 12);
        int m = Math.floorMod(month, 12) + 1;
        long days = daysFromCivil(year, m, 1);
        return days * 86_400 + d.seconds();
    }

    private static long daysFromCivil(long y, int m, int d) {
        y -= m <= 2 ? 1 : 0;
        long era = Math.floorDiv(y, 400);
        long yoe = y - era * 400;
        long doy = (153L * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146_097 + doe - 719_468;
    }

    /**
     * The order of two dates or times: on the time line when both or neither have a timezone; otherwise the one without
     * is taken at each timezone from -14:00 to +14:00, and the two are ordered only when every such instant agrees.
     */
    private static int dateTime(DateTimeValue a, DateTimeValue b) {
        long sa = a.epochSeconds();
        long sb = b.epochSeconds();
        if (a.hasTimezone() == b.hasTimezone()) {
            int c = Long.compare(sa, sb);
            return Integer.signum(c != 0 ? c : Integer.compare(a.nano(), b.nano()));
        }
        boolean aLocal = !a.hasTimezone();
        long local = aLocal ? sa : sb;
        long zoned = aLocal ? sb : sa;
        int localNano = aLocal ? a.nano() : b.nano();
        int zonedNano = aLocal ? b.nano() : a.nano();
        // the local value's instants run from local - 14h (at +14:00) to local + 14h (at -14:00)
        int c;
        if (compareInstant(local + FOURTEEN_HOURS, localNano, zoned, zonedNano) < 0) c = -1;
        else if (compareInstant(local - FOURTEEN_HOURS, localNano, zoned, zonedNano) > 0) c = 1;
        else return INCOMPARABLE;
        return aLocal ? c : -c;
    }

    private static int compareInstant(long s1, int n1, long s2, int n2) {
        int c = Long.compare(s1, s2);
        return c != 0 ? c : Integer.compare(n1, n2);
    }

    /**
     * Whether {@code a} and {@code b} are equal or identical, as an enumeration compares them: values of different
     * primitives never are; NaN is identical to NaN; a list of one item is its item.
     */
    static boolean equal(Object a, Object b) {
        if (a instanceof List<?> la) {
            if (b instanceof List<?> lb) {
                if (la.size() != lb.size()) return false;
                for (int i = 0; i < la.size(); i++) if (!equal(la.get(i), lb.get(i))) return false;
                return true;
            }
            return la.size() == 1 && equal(la.getFirst(), b);
        }
        if (b instanceof List<?> lb) return lb.size() == 1 && equal(a, lb.getFirst());
        AtomicValue x = (AtomicValue) a;
        AtomicValue y = (AtomicValue) b;
        if (primitive(x) != primitive(y)) return false;
        return switch (x) {
            case StringValue s -> s.value().equals(((StringValue) y).value());
            case BooleanValue v -> v.value() == ((BooleanValue) y).value();
            case DoubleValue d -> d.value() == ((DoubleValue) y).value() || Double.isNaN(d.value()) && Double.isNaN(((DoubleValue) y).value());
            case FloatValue f -> f.value() == ((FloatValue) y).value() || Float.isNaN(f.value()) && Float.isNaN(((FloatValue) y).value());
            case IntegerValue i -> compare(i, y) == 0;
            case DecimalValue d -> compare(d, y) == 0;
            case DurationValue d -> d.months() == ((DurationValue) y).months() && d.seconds() == ((DurationValue) y).seconds()
                    && d.nanos() == ((DurationValue) y).nanos();
            case DateTimeValue d -> compare(d, y) == 0;
            case QNameValue q -> q.name().equals(((QNameValue) y).name());
            case BinaryValue v -> v.sameKey(y);
            default -> x.sameKey(y);
        };
    }

    /** The primitive whose value space {@code v} is in; {@code xs:untypedAtomic} for itself. */
    private static BuiltInType primitive(AtomicValue v) { return v.type().primitive(); }

    /** A hash that is equal for any two values {@link #equal} calls equal. */
    static int hash(Object value) {
        if (value instanceof List<?> l) {
            if (l.size() == 1) return hash(l.getFirst());
            int h = 1;
            for (Object o : l) h = h * 31 + hash(o);
            return h;
        }
        return switch ((AtomicValue) value) {
            case StringValue s -> s.value().hashCode();
            case IntegerValue i -> i.isLong() ? Long.hashCode(i.longValue()) : decimalHash(i.decimalValue());
            case DecimalValue d -> decimalHash(d.value());
            case DoubleValue d -> d.value() == 0 ? 0 : Double.hashCode(d.value());
            case FloatValue f -> f.value() == 0 ? 0 : Float.hashCode(f.value());
            case DurationValue d -> (Long.hashCode(d.months()) * 31 + Long.hashCode(d.seconds())) * 31 + d.nanos();
            case DateTimeValue d -> Long.hashCode(d.epochSeconds()) * 31 + d.nano();
            case QNameValue q -> q.name().hashCode();
            case AtomicValue v -> v.keyHash();
        };
    }

    /** The hash of a decimal: that of its long when it is whole and fits one, so that 5, 5.0 and the integer 5 hash alike. */
    private static int decimalHash(BigDecimal d) {
        if (d.signum() == 0) return 0;
        Charges.work(Charges.bits(d), 2);
        BigDecimal s = d.stripTrailingZeros();
        if (s.scale() <= 0 && s.scale() > -19 && s.precision() - s.scale() <= 19) {
            BigInteger whole = s.toBigIntegerExact();
            if (whole.bitLength() < 64) return Long.hashCode(whole.longValue());
        }
        return s.hashCode();
    }

    /**
     * The length of an atomic value as the length facets count it: characters of a string or URI, octets of binary
     * data; -1 for a QName or NOTATION, whose length every value meets.
     */
    static long length(AtomicValue v) {
        return switch (v) {
            case StringValue s -> s.value().codePointCount(0, s.value().length());
            case BinaryValue b -> b.length();
            default -> -1;
        };
    }

    /**
     * The total digits of a decimal value: the fewest digits that write it, the ones before the point and every one
     * after it up to its last non-zero digit; at least the number of its fraction digits. Zero has none.
     */
    static int totalDigits(AtomicValue v) {
        if (v instanceof IntegerValue i && i.isLong()) {
            long n = Math.abs(i.longValue());
            if (n == 0) return 0;
            return n < 0 ? 19 : 19 - countLeadingDecimalZeros(n);
        }
        Charges.work(Charges.bits(decimal(v)), 2);
        BigDecimal d = decimal(v).stripTrailingZeros();
        if (d.signum() == 0) return 0;
        int scale = d.scale();
        BigInteger unscaled = d.unscaledValue().abs();
        int digits = unscaled.toString().length();
        if (scale < 0) return digits - scale;
        return Math.max(digits, scale);
    }

    private static int countLeadingDecimalZeros(long n) {
        long p = 1_000_000_000_000_000_000L;
        int zeros = 0;
        while (n < p) {
            zeros++;
            p /= 10;
        }
        return zeros;
    }

    /** The fraction digits of a decimal value: those after the point up to its last non-zero digit. */
    static int fractionDigits(AtomicValue v) {
        if (v instanceof IntegerValue) return 0;
        BigDecimal d = ((DecimalValue) v).value();
        if (d.scale() <= 0) return 0;
        Charges.strip(d);
        return Math.max(d.stripTrailingZeros().scale(), 0);
    }
}
