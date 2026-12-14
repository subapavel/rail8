package dev.rail8.xslt.xdm;

/**
 * An {@code xs:duration}, {@code xs:yearMonthDuration} or {@code xs:dayTimeDuration}: a number of months and a number of
 * seconds with nanoseconds, all of one sign. Fractional seconds past the ninth digit are dropped.
 */
public final class DurationValue extends AtomicValue {

    private final long months;
    private final long seconds;
    private final int nanos;
    private final BuiltInType type;

    private DurationValue(long months, long seconds, int nanos, BuiltInType type) {
        this.months = months;
        this.seconds = seconds;
        this.nanos = nanos;
        this.type = type;
    }

    /**
     * A duration of {@code type}: {@code months}, {@code seconds} and {@code nanos} all of one sign (zero goes with
     * either), the months zero for a day-time duration and the seconds zero for a year-month one.
     */
    public static DurationValue of(long months, long seconds, int nanos, BuiltInType type) {
        boolean negative = months < 0 || seconds < 0 || nanos < 0;
        boolean positive = months > 0 || seconds > 0 || nanos > 0;
        if (negative && positive || nanos <= -1_000_000_000 || nanos >= 1_000_000_000
                || type == BuiltInType.DAY_TIME_DURATION && months != 0
                || type == BuiltInType.YEAR_MONTH_DURATION && (seconds != 0 || nanos != 0)) {
            throw new IllegalArgumentException("not a duration of " + type);
        }
        return new DurationValue(months, seconds, nanos, type);
    }

    /** The lexical form of {@code type}'s durations, around whitespace; FORG0001 otherwise, FODT0002 when too large. */
    static DurationValue parse(BuiltInType type, String lexical) {
        String s = XmlChars.trim(lexical);
        int n = s.length();
        int i = 0;
        boolean negative = i < n && s.charAt(i) == '-';
        if (negative) i++;
        if (i >= n || s.charAt(i++) != 'P') throw invalid(type, lexical);
        long years = -1;
        long monthPart = -1;
        long days = -1;
        long hours = -1;
        long minutes = -1;
        long wholeSeconds = -1;
        int nanoPart = 0;
        boolean time = false;
        boolean any = false;
        boolean anyTime = false;
        // the designators in order: Y M D, then T, then H M S; each at most once
        int order = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c == 'T') {
                if (time) throw invalid(type, lexical);
                time = true;
                order = 3;
                i++;
                continue;
            }
            int start = i;
            while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            int digitsEnd = i;
            int fractionStart = -1;
            if (i < n && s.charAt(i) == '.') {
                i++;
                fractionStart = i;
                while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            }
            if (i >= n || start == i || fractionStart == start + 1 && i == fractionStart) throw invalid(type, lexical);
            char designator = s.charAt(i++);
            int rank = switch (designator) {
                case 'Y' -> time ? -1 : 0;
                case 'M' -> time ? 4 : 1;
                case 'D' -> time ? -1 : 2;
                case 'H' -> time ? 3 : -1;
                case 'S' -> time ? 5 : -1;
                default -> -1;
            };
            if (rank < order || rank < 0 || fractionStart >= 0 && designator != 'S') throw invalid(type, lexical);
            order = rank + 1;
            long value = digitsEnd == start ? 0 : number(s, start, digitsEnd);
            switch (rank) {
                case 0 -> years = value;
                case 1 -> monthPart = value;
                case 2 -> days = value;
                case 3 -> hours = value;
                case 4 -> minutes = value;
                default -> {
                    wholeSeconds = value;
                    if (fractionStart >= 0) nanoPart = nanos(s, fractionStart, i - 1);
                }
            }
            any = true;
            if (time) anyTime = true;
        }
        if (!any || time && !anyTime) throw invalid(type, lexical);
        boolean dayTime = days >= 0 || hours >= 0 || minutes >= 0 || wholeSeconds >= 0;
        boolean yearMonth = years >= 0 || monthPart >= 0;
        if (type == BuiltInType.YEAR_MONTH_DURATION && dayTime || type == BuiltInType.DAY_TIME_DURATION && yearMonth) {
            throw invalid(type, lexical);
        }
        try {
            long months = Math.addExact(Math.multiplyExact(Math.max(years, 0), 12), Math.max(monthPart, 0));
            long seconds = Math.addExact(Math.addExact(Math.multiplyExact(Math.max(days, 0), 86_400),
                    Math.multiplyExact(Math.max(hours, 0), 3_600)), Math.addExact(Math.multiplyExact(Math.max(minutes, 0), 60),
                    Math.max(wholeSeconds, 0)));
            return negative ? new DurationValue(-months, -seconds, -nanoPart, type) : new DurationValue(months, seconds, nanoPart, type);
        } catch (ArithmeticException e) {
            throw XdmError.of("FODT0002", "the duration is too large: " + (s.length() > 40 ? s.substring(0, 40) + "…" : s));
        }
    }

    /** The digits {@code s[from, to)} as a number; FODT0002 when it overflows a long. */
    private static long number(String s, int from, int to) {
        long v = 0;
        for (int i = from; i < to; i++) {
            try {
                v = Math.addExact(Math.multiplyExact(v, 10), s.charAt(i) - '0');
            } catch (ArithmeticException e) {
                throw XdmError.of("FODT0002", "a component of the duration is too large");
            }
        }
        return v;
    }

    /** The fraction digits {@code s[from, to)} as nanoseconds, past the ninth dropped. */
    static int nanos(String s, int from, int to) {
        int v = 0;
        for (int i = 0; i < 9; i++) v = v * 10 + (from + i < to ? s.charAt(from + i) - '0' : 0);
        return v;
    }

    /** The months, of the duration's sign. */
    public long months() { return months; }

    /** The whole seconds, of the duration's sign. */
    public long seconds() { return seconds; }

    /** The nanoseconds past the whole seconds, of the duration's sign. */
    public int nanos() { return nanos; }

    @Override
    public BuiltInType type() { return type; }

    @Override
    public String stringValue() {
        boolean negative = months < 0 || seconds < 0 || nanos < 0;
        long m = Math.abs(months);
        long sec = Math.abs(seconds);
        int ns = Math.abs(nanos);
        if (m == 0 && sec == 0 && ns == 0) return type == BuiltInType.YEAR_MONTH_DURATION ? "P0M" : "PT0S";
        StringBuilder b = new StringBuilder(24);
        if (negative) b.append('-');
        b.append('P');
        if (m / 12 != 0) b.append(m / 12).append('Y');
        if (m % 12 != 0) b.append(m % 12).append('M');
        long days = sec / 86_400;
        long rest = sec % 86_400;
        if (days != 0) b.append(days).append('D');
        if (rest != 0 || ns != 0) {
            b.append('T');
            if (rest / 3_600 != 0) b.append(rest / 3_600).append('H');
            if (rest % 3_600 / 60 != 0) b.append(rest % 3_600 / 60).append('M');
            if (rest % 60 != 0 || ns != 0) {
                b.append(rest % 60);
                fraction(b, ns);
                b.append('S');
            }
        }
        return b.toString();
    }

    /** Appends {@code .digits} for {@code nanos}, trailing zeros dropped; nothing when zero. */
    static void fraction(StringBuilder b, int nanos) {
        if (nanos == 0) return;
        String digits = Integer.toString(1_000_000_000 + nanos).substring(1);
        int end = digits.length();
        while (digits.charAt(end - 1) == '0') end--;
        b.append('.').append(digits, 0, end);
    }

    @Override
    public boolean sameKey(AtomicValue other) {
        return other instanceof DurationValue d && months == d.months && seconds == d.seconds && nanos == d.nanos;
    }

    @Override
    public int keyHash() { return (Long.hashCode(months) * 31 + Long.hashCode(seconds)) * 31 + nanos; }
}
