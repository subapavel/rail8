package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;

/**
 * {@code fn:parse-ietf-date}: reads the date forms of HTTP (RFC 822 and 1123, RFC 850, POSIX {@code asctime}) by the
 * grammar of F&O 3.1 §9.9.1 into an {@code xs:dateTime} with a timezone. Names match their ASCII spelling in either
 * case; whitespace is space, tab, carriage return and line feed. A string outside the grammar, or one that names no
 * date (31 February, hour 25, an offset past 14 hours), is FORG0010. One pass over the string.
 */
final class IetfDate {

    private static final long[] DAYS = codes("mon", "tue", "wed", "thu", "fri", "sat", "sun",
            "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday");
    private static final long[] MONTHS = codes("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");
    private static final long[] ZONES = codes("ut", "utc", "gmt", "est", "edt", "cst", "cdt", "mst", "mdt", "pst", "pdt");
    /** The offset in minutes of each name of {@link #ZONES}. */
    private static final int[] ZONE_MINUTES = {0, 0, 0, -300, -240, -360, -300, -420, -360, -480, -420};

    private final String s;
    private final int n;
    private final int at;
    private int i;
    private int hour;
    private int minute;
    private int second;
    private int nano;
    /** The offset in minutes. */
    private int zone;

    private IetfDate(String s, int at) {
        this.s = s;
        this.n = s.length();
        this.at = at;
    }

    /** The dateTime {@code s} spells; FORG0010, placed at {@code at}, when it spells none. */
    static DateTimeValue parse(String s, int at) {
        return new IetfDate(s, at).input();
    }

    private DateTimeValue input() {
        space();
        int start = i;
        if (index(DAYS, letters()) >= 0) {
            if (at(',')) i++;
            needSpace();
        } else {
            i = start;
        }
        int day;
        int month;
        int year;
        if (digit()) {
            day = digits(1, 2);
            separator();
            month = month();
            separator();
            year = year();
            needSpace();
            time();
        } else {
            month = month();
            separator();
            day = digits(1, 2);
            needSpace();
            time();
            needSpace();
            year = year();
        }
        space();
        if (i != n) throw invalid();
        return value(year, month, day);
    }

    private DateTimeValue value(int year, int month, int day) {
        if (day < 1 || day > DateTimeValue.daysIn(year, month) || minute > 59 || second > 59 || hour > 24
                || hour == 24 && (minute != 0 || second != 0 || nano != 0)) {
            throw invalid();
        }
        if (hour == 24) {
            int[] next = DateTimeValue.civilFromDays(DateTimeValue.daysFromCivil(year, month, day) + 1);
            return DateTimeValue.of(BuiltInType.DATE_TIME, next[0], next[1], next[2], 0, 0, 0, 0, zone);
        }
        return DateTimeValue.of(BuiltInType.DATE_TIME, year, month, day, hour, minute, second, nano, zone);
    }

    /** {@code hours ":" minutes (":" seconds)? (S? timezone)?}, into the fields of the time and its offset. */
    private void time() {
        hour = digits(1, 2);
        expect(':');
        minute = digits(2, 2);
        if (at(':')) {
            i++;
            second = digits(2, 2);
            if (at('.')) {
                i++;
                int from = i;
                while (digit()) i++;
                if (i == from) throw invalid();
                for (int k = 0; k < 9; k++) nano = nano * 10 + (from + k < i ? s.charAt(from + k) - '0' : 0);
            }
        }
        int back = i;
        space();
        if (at('+') || at('-')) {
            zone = offset();
            int beforeName = i;
            space();
            if (at('(')) {
                i++;
                space();
                if (index(ZONES, letters()) < 0) throw invalid();
                space();
                expect(')');
            } else {
                i = beforeName;
            }
        } else {
            int name = index(ZONES, letters());
            if (name >= 0) {
                zone = ZONE_MINUTES[name];
            } else {
                i = back;
            }
        }
    }

    /** {@code ("+"|"-") hours ":"? minutes?}, one to four digits read as H, HH, HMM or HHMM: the offset in minutes. */
    private int offset() {
        int sign = s.charAt(i++) == '-' ? -1 : 1;
        int from = i;
        while (digit()) i++;
        int run = i - from;
        int hours;
        int minutes = 0;
        if (run == 1 || run == 2) {
            hours = number(from, i);
            if (at(':')) {
                i++;
                if (digit()) minutes = digits(2, 2);
            }
        } else if (run == 3 || run == 4) {
            hours = number(from, i - 2);
            minutes = number(i - 2, i);
        } else {
            throw invalid();
        }
        if (minutes > 59 || hours * 60 + minutes > 14 * 60) throw invalid();
        return sign * (hours * 60 + minutes);
    }

    /** {@code year}: two digits, 1900 added, or four. */
    private int year() {
        int from = i;
        while (digit()) i++;
        if (i - from == 2) return 1900 + number(from, i);
        if (i - from == 4) return number(from, i);
        throw invalid();
    }

    /** {@code monthname}: 1 to 12. */
    private int month() {
        int m = index(MONTHS, letters());
        if (m < 0) throw invalid();
        return m + 1;
    }

    /** {@code dsep}: whitespace, a hyphen, or a hyphen with whitespace around it. */
    private void separator() {
        boolean spaced = space();
        if (at('-')) {
            i++;
            space();
        } else if (!spaced) {
            throw invalid();
        }
    }

    /** A run of {@code min} to {@code max} digits, as a number. */
    private int digits(int min, int max) {
        int from = i;
        while (digit()) i++;
        if (i - from < min || i - from > max) throw invalid();
        return number(from, i);
    }

    private int number(int from, int to) {
        int v = 0;
        for (int k = from; k < to; k++) v = v * 10 + s.charAt(k) - '0';
        return v;
    }

    /** The ASCII letters from here, as the code of {@link #code}; 0 for none or more than twelve. */
    private long letters() {
        long code = 0;
        int from = i;
        while (i < n) {
            char c = s.charAt(i);
            char lower = (char) (c | 0x20);
            if (lower < 'a' || lower > 'z') break;
            code = code << 5 | lower - 'a' + 1;
            i++;
        }
        return i - from > 12 ? 0 : code;
    }

    private static long[] codes(String... names) {
        long[] codes = new long[names.length];
        for (int k = 0; k < names.length; k++) {
            long code = 0;
            for (int j = 0; j < names[k].length(); j++) code = code << 5 | names[k].charAt(j) - 'a' + 1;
            codes[k] = code;
        }
        return codes;
    }

    private static int index(long[] codes, long code) {
        if (code == 0) return -1;
        for (int k = 0; k < codes.length; k++) if (codes[k] == code) return k;
        return -1;
    }

    /** Skips whitespace; whether there was any. */
    private boolean space() {
        int from = i;
        while (i < n) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') break;
            i++;
        }
        return i > from;
    }

    private void needSpace() {
        if (!space()) throw invalid();
    }

    private boolean at(char c) { return i < n && s.charAt(i) == c; }

    private boolean digit() { return i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9'; }

    private void expect(char c) {
        if (!at(c)) throw invalid();
        i++;
    }

    private RuntimeException invalid() {
        String shown = s.length() > 60 ? s.substring(0, 60) + "…" : s;
        return Errors.dynamic("FORG0010", "not a date of the IETF forms: \"" + shown + "\"", at);
    }
}
