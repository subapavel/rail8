package dev.rail8.xslt.xdm;

/**
 * A value of one of the eight date and time primitives, or of {@code xs:dateTimeStamp}: the fields its type has, with
 * an optional timezone as an offset in minutes. Years follow XSD 1.1: year 0 is 1 BCE and is a leap year. Fractional
 * seconds past the ninth digit are dropped. A field the type lacks holds the value of the reference date 1972-12-31,
 * except that a missing day is the last day of the value's month, so that values of one type compare field by field.
 */
public final class DateTimeValue extends AtomicValue {

    /** The timezone of a value that has none. */
    public static final int NO_TIMEZONE = Integer.MIN_VALUE;

    private final BuiltInType type;
    private final int year;
    private final int month;
    private final int day;
    private final int hour;
    private final int minute;
    private final int second;
    private final int nano;
    private final int timezone;

    private DateTimeValue(BuiltInType type, int year, int month, int day, int hour, int minute, int second, int nano, int timezone) {
        this.type = type;
        this.year = year;
        this.month = month;
        this.day = day;
        this.hour = hour;
        this.minute = minute;
        this.second = second;
        this.nano = nano;
        this.timezone = timezone;
    }

    /**
     * A value of {@code type} from its fields; the fields its type lacks are ignored. IllegalArgumentException when a
     * field is out of its range.
     */
    public static DateTimeValue of(BuiltInType type, int year, int month, int day, int hour, int minute, int second, int nano, int timezone) {
        DateTimeValue v = fill(type, year, month, day, hour, minute, second, nano, timezone);
        if (v.month < 1 || v.month > 12 || v.day < 1 || v.day > daysIn(type == BuiltInType.G_MONTH_DAY || type == BuiltInType.G_DAY
                ? 2000 : v.year, v.month) || v.hour < 0 || v.hour > 23 || v.minute < 0 || v.minute > 59 || v.second < 0
                || v.second > 59 || v.nano < 0 || v.nano > 999_999_999 || timezone != NO_TIMEZONE && Math.abs(timezone) > 14 * 60
                || type == BuiltInType.DATE_TIME_STAMP && timezone == NO_TIMEZONE) {
            throw new IllegalArgumentException("a field is out of range for " + type);
        }
        return v;
    }

    private static DateTimeValue fill(BuiltInType type, int year, int month, int day, int hour, int minute, int second, int nano, int timezone) {
        boolean hasYear = type != BuiltInType.TIME && type != BuiltInType.G_MONTH_DAY && type != BuiltInType.G_DAY && type != BuiltInType.G_MONTH;
        boolean hasMonth = type != BuiltInType.TIME && type != BuiltInType.G_YEAR && type != BuiltInType.G_DAY;
        boolean hasDay = type != BuiltInType.TIME && type != BuiltInType.G_YEAR_MONTH && type != BuiltInType.G_YEAR && type != BuiltInType.G_MONTH;
        boolean hasTime = type == BuiltInType.DATE_TIME || type == BuiltInType.DATE_TIME_STAMP || type == BuiltInType.TIME;
        int y = hasYear ? year : 1972;
        int m = hasMonth ? month : 12;
        return new DateTimeValue(type, y, m, hasDay ? day : m >= 1 && m <= 12 ? daysIn(y, m) : 31,
                hasTime ? hour : 0, hasTime ? minute : 0, hasTime ? second : 0, hasTime ? nano : 0, timezone);
    }

    /** The number of days of {@code month} in {@code year}. */
    public static int daysIn(int year, int month) {
        return switch (month) {
            case 2 -> isLeap(year) ? 29 : 28;
            case 4, 6, 9, 11 -> 30;
            default -> 31;
        };
    }

    /** Whether {@code year} is a leap year of the proleptic Gregorian calendar, year 0 included. */
    public static boolean isLeap(int year) { return year % 4 == 0 && (year % 100 != 0 || year % 400 == 0); }

    /** The lexical form of {@code type}'s values, around whitespace; FORG0001 otherwise, FODT0001 for a year too large. */
    static DateTimeValue parse(BuiltInType type, String lexical) {
        Cursor c = new Cursor(XmlChars.trim(lexical), type, lexical);
        int year = 1972;
        int month = 12;
        int day = 1;
        int hour = 0;
        int minute = 0;
        int second = 0;
        int nano = 0;
        switch (type) {
            case DATE_TIME, DATE_TIME_STAMP, DATE, G_YEAR_MONTH, G_YEAR -> {
                year = c.year();
                if (type != BuiltInType.G_YEAR) {
                    c.expect('-');
                    month = c.two();
                    if (type != BuiltInType.G_YEAR_MONTH) {
                        c.expect('-');
                        day = c.two();
                    }
                }
                if (type == BuiltInType.DATE_TIME || type == BuiltInType.DATE_TIME_STAMP) c.expect('T');
            }
            case G_MONTH_DAY, G_MONTH -> {
                c.expect('-');
                c.expect('-');
                month = c.two();
                if (type == BuiltInType.G_MONTH_DAY) {
                    c.expect('-');
                    day = c.two();
                }
            }
            case G_DAY -> {
                c.expect('-');
                c.expect('-');
                c.expect('-');
                day = c.two();
            }
            default -> { }
        }
        boolean hasTime = type == BuiltInType.DATE_TIME || type == BuiltInType.DATE_TIME_STAMP || type == BuiltInType.TIME;
        boolean endOfDay = false;
        if (hasTime) {
            hour = c.two();
            c.expect(':');
            minute = c.two();
            c.expect(':');
            second = c.two();
            if (c.at('.')) {
                c.i++;
                int from = c.i;
                while (c.i < c.s.length() && c.s.charAt(c.i) >= '0' && c.s.charAt(c.i) <= '9') c.i++;
                if (c.i == from) throw c.invalid();
                nano = DurationValue.nanos(c.s, from, c.i);
            }
            if (hour == 24) {
                if (minute != 0 || second != 0 || nano != 0) throw c.invalid();
                hour = 0;
                endOfDay = true;
            }
        }
        int timezone = NO_TIMEZONE;
        if (c.at('Z')) {
            c.i++;
            timezone = 0;
        } else if (c.at('+') || c.at('-')) {
            boolean minus = c.s.charAt(c.i++) == '-';
            int h = c.two();
            c.expect(':');
            int m = c.two();
            if (h > 14 || m > 59 || h == 14 && m != 0) throw c.invalid();
            timezone = (minus ? -1 : 1) * (h * 60 + m);
        }
        if (c.i != c.s.length() || type == BuiltInType.DATE_TIME_STAMP && timezone == NO_TIMEZONE) throw c.invalid();
        int dayLimit = type == BuiltInType.G_MONTH_DAY || type == BuiltInType.G_DAY ? daysIn(2000, month) : daysIn(year, month);
        if (month < 1 || month > 12 || day < 1 || day > dayLimit || hour > 23 || minute > 59 || second > 59) throw c.invalid();
        if (c.yearTooLarge) throw XdmError.of("FODT0001", "the year of " + type + " is too large");
        DateTimeValue v = fill(type, year, month, day, hour, minute, second, nano, timezone);
        if (endOfDay && type != BuiltInType.TIME) {
            long days = daysFromCivil(year, month, day) + 1;
            int[] ymd = civilFromDays(days);
            v = new DateTimeValue(type, ymd[0], ymd[1], ymd[2], 0, 0, 0, 0, timezone);
        }
        return v;
    }

    /** Reads a lexical form of a date or time. */
    private static final class Cursor {
        final String s;
        final BuiltInType type;
        final String lexical;
        int i;
        /** Whether the year has more digits than a value keeps: FODT0001 once the rest of the form is read. */
        boolean yearTooLarge;

        Cursor(String s, BuiltInType type, String lexical) {
            this.s = s;
            this.type = type;
            this.lexical = lexical;
        }

        boolean at(char c) { return i < s.length() && s.charAt(i) == c; }

        void expect(char c) {
            if (!at(c)) throw invalid();
            i++;
        }

        int two() {
            if (i + 2 > s.length() || !Numbers.digits(s, i, i + 2)) throw invalid();
            int v = (s.charAt(i) - '0') * 10 + s.charAt(i + 1) - '0';
            i += 2;
            return v;
        }

        /**
         * A year: four digits or more, no leading zero past four, an optional minus. One of more than nine digits stands
         * as a year from 2000 to 2399 that is a leap year when it is, so that its days are checked as its own.
         */
        int year() {
            boolean minus = at('-');
            if (minus) i++;
            int from = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            int n = i - from;
            if (n < 4 || n > 4 && s.charAt(from) == '0') throw invalid();
            if (n > 9) {
                yearTooLarge = true;
                return 2000 + Integer.parseInt(s, i - 4, i, 10) % 400;
            }
            int y = Integer.parseInt(s, from, i, 10);
            return minus ? -y : y;
        }

        XdmError invalid() { return AtomicValue.invalid(type, lexical); }
    }

    /** The days from 1970-01-01 to the given date of the proleptic Gregorian calendar. */
    public static long daysFromCivil(long y, int m, int d) {
        y -= m <= 2 ? 1 : 0;
        long era = Math.floorDiv(y, 400);
        long yoe = y - era * 400;
        long doy = (153L * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146_097 + doe - 719_468;
    }

    /** The date of the proleptic Gregorian calendar {@code days} after 1970-01-01, as year, month and day. */
    public static int[] civilFromDays(long days) {
        long z = days + 719_468;
        long era = Math.floorDiv(z, 146_097);
        long doe = z - era * 146_097;
        long yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
        long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        long mp = (5 * doy + 2) / 153;
        int d = (int) (doy - (153 * mp + 2) / 5 + 1);
        int m = (int) (mp < 10 ? mp + 3 : mp - 9);
        long y = yoe + era * 400 + (m <= 2 ? 1 : 0);
        return new int[] {(int) y, m, d};
    }

    public int year() { return year; }

    public int month() { return month; }

    public int day() { return day; }

    public int hour() { return hour; }

    public int minute() { return minute; }

    public int second() { return second; }

    public int nano() { return nano; }

    /** The timezone's offset in minutes, or {@link #NO_TIMEZONE}. */
    public int timezone() { return timezone; }

    public boolean hasTimezone() { return timezone != NO_TIMEZONE; }

    /** The seconds from 1970-01-01T00:00:00Z to this value, its timezone applied, or none applied when it has none. */
    public long epochSeconds() {
        long s = daysFromCivil(year, month, day) * 86_400 + hour * 3_600L + minute * 60L + second;
        return timezone == NO_TIMEZONE ? s : s - timezone * 60L;
    }

    @Override
    public BuiltInType type() { return type; }

    @Override
    public String stringValue() {
        StringBuilder b = new StringBuilder(32);
        switch (type) {
            case DATE_TIME, DATE_TIME_STAMP, DATE, G_YEAR_MONTH, G_YEAR -> {
                if (year < 0) b.append('-');
                String y = Integer.toString(Math.abs(year));
                b.repeat('0', Math.max(0, 4 - y.length())).append(y);
                if (type != BuiltInType.G_YEAR) {
                    two(b.append('-'), month);
                    if (type != BuiltInType.G_YEAR_MONTH) two(b.append('-'), day);
                }
                if (type == BuiltInType.DATE_TIME || type == BuiltInType.DATE_TIME_STAMP) b.append('T');
            }
            case G_MONTH_DAY -> two(two(b.append("--"), month).append('-'), day);
            case G_MONTH -> two(b.append("--"), month);
            case G_DAY -> two(b.append("---"), day);
            default -> { }
        }
        if (type == BuiltInType.DATE_TIME || type == BuiltInType.DATE_TIME_STAMP || type == BuiltInType.TIME) {
            two(two(two(b, hour).append(':'), minute).append(':'), second);
            DurationValue.fraction(b, nano);
        }
        if (timezone == 0) {
            b.append('Z');
        } else if (timezone != NO_TIMEZONE) {
            b.append(timezone < 0 ? '-' : '+');
            two(two(b, Math.abs(timezone) / 60).append(':'), Math.abs(timezone) % 60);
        }
        return b.toString();
    }

    private static StringBuilder two(StringBuilder b, int v) { return b.append((char) ('0' + v / 10)).append((char) ('0' + v % 10)); }

    @Override
    public boolean sameKey(AtomicValue other) {
        return other instanceof DateTimeValue d && type.primitive() == d.type.primitive()
                && (timezone == NO_TIMEZONE) == (d.timezone == NO_TIMEZONE)
                && epochSeconds() == d.epochSeconds() && nano == d.nano;
    }

    @Override
    public int keyHash() { return (type.primitive().ordinal() * 31 + Long.hashCode(epochSeconds())) * 31 + nano; }
}
