package dev.rail8.xslt.oracle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * The fuzzer of dates, times and durations: from a seed, one XPath expression over the eight date and time types, the
 * three durations and the values derived from them. It builds by type, so that most of what it makes is well-typed: the
 * constructors and casts, the functions of F&O 3.1 §8 and §9 but the ones that format, the arithmetic and comparisons
 * between them, and the sequence functions that compare them. Some errors are there on purpose: a literal out of range,
 * a cast between types that do not convert, a comparison across types, an overflow, a division by zero, an IETF date
 * that is not one. Its literals stay within the limits Saxon-HE sets on durations. It reads no clock but the oracle's
 * fixed one, in UTC. The same seed always gives the same expression.
 */
final class Dates {

    /** The name of the generator in every case id it makes; a changed grammar takes a new one. */
    static final String VERSION = "dates-v1";

    private static final int DEPTH = 3;

    private enum T { DATE_TIME, DATE, TIME, YEAR_MONTH, DAY_TIME, DURATION, G, INT, NUM, STR, BOOL }

    private final SplittableRandom random;

    private Dates(long seed) {
        this.random = new SplittableRandom(seed * 0xBF58476D1CE4E5B9L + 0x94D049BB133111EBL);
    }

    /** The cases of the seeds from {@code from} below {@code to}, each on {@code document}. */
    static List<Case> cases(long from, long to, byte[] document) {
        List<Case> cases = new ArrayList<>();
        for (long seed = from; seed < to; seed++) cases.add(Case.xpath(VERSION + "/" + seed, expression(seed), Map.of(), document));
        return cases;
    }

    /** The expression of {@code seed}. */
    static String expression(long seed) {
        Dates g = new Dates(seed);
        return switch (g.random.nextInt(8)) {
            case 0, 1 -> g.gen(T.STR, DEPTH);
            case 2, 3 -> g.gen(T.BOOL, DEPTH);
            case 4 -> g.gen(T.INT, DEPTH);
            case 5 -> g.sequence(DEPTH);
            default -> g.gen(g.pick(T.DATE_TIME, T.DATE, T.TIME, T.YEAR_MONTH, T.DAY_TIME, T.DURATION, T.G), DEPTH);
        };
    }

    private String gen(T type, int depth) {
        if (depth <= 0 || random.nextInt(10) < 3) return leaf(type);
        int d = depth - 1;
        return switch (type) {
            case DATE_TIME -> pick(
                    "(" + gen(T.DATE_TIME, d) + " " + pick("+", "-") + " " + gen(pick(T.YEAR_MONTH, T.DAY_TIME), d) + ")",
                    "(" + gen(pick(T.YEAR_MONTH, T.DAY_TIME), d) + " + " + gen(T.DATE_TIME, d) + ")",
                    "adjust-dateTime-to-timezone(" + gen(T.DATE_TIME, d) + zoneArgument(d) + ")",
                    "dateTime(" + gen(T.DATE, d) + ", " + gen(T.TIME, d) + ")",
                    "xs:dateTime(" + gen(pick(T.DATE, T.STR), d) + ")",
                    "parse-ietf-date(" + ietf() + ")");
            case DATE -> pick(
                    "(" + gen(T.DATE, d) + " " + pick("+", "-") + " " + gen(pick(T.YEAR_MONTH, T.DAY_TIME), d) + ")",
                    "adjust-date-to-timezone(" + gen(T.DATE, d) + zoneArgument(d) + ")",
                    "xs:date(" + gen(pick(T.DATE_TIME, T.STR), d) + ")");
            case TIME -> pick(
                    "(" + gen(T.TIME, d) + " " + pick("+", "-") + " " + gen(T.DAY_TIME, d) + ")",
                    "adjust-time-to-timezone(" + gen(T.TIME, d) + zoneArgument(d) + ")",
                    "xs:time(" + gen(pick(T.DATE_TIME, T.STR), d) + ")");
            case YEAR_MONTH -> pick(
                    "(" + gen(T.YEAR_MONTH, d) + " " + pick("+", "-") + " " + gen(T.YEAR_MONTH, d) + ")",
                    "(" + gen(T.YEAR_MONTH, d) + " " + pick("*", "div") + " " + gen(T.NUM, d) + ")",
                    "(" + gen(T.NUM, d) + " * " + gen(T.YEAR_MONTH, d) + ")",
                    "xs:yearMonthDuration(" + gen(pick(T.DURATION, T.DAY_TIME, T.STR), d) + ")");
            case DAY_TIME -> pick(
                    "(" + gen(T.DATE_TIME, d) + " - " + gen(T.DATE_TIME, d) + ")",
                    "(" + gen(T.DATE, d) + " - " + gen(T.DATE, d) + ")",
                    "(" + gen(T.TIME, d) + " - " + gen(T.TIME, d) + ")",
                    "(" + gen(T.DAY_TIME, d) + " " + pick("+", "-") + " " + gen(T.DAY_TIME, d) + ")",
                    "(" + gen(T.DAY_TIME, d) + " " + pick("*", "div") + " " + gen(T.NUM, d) + ")",
                    "xs:dayTimeDuration(" + gen(pick(T.DURATION, T.YEAR_MONTH, T.STR), d) + ")",
                    "timezone-from-" + pick("dateTime(" + gen(T.DATE_TIME, d), "date(" + gen(T.DATE, d), "time(" + gen(T.TIME, d)) + ")",
                    "implicit-timezone()");
            case DURATION -> "xs:duration(" + gen(pick(T.YEAR_MONTH, T.DAY_TIME, T.STR), d) + ")";
            case G -> "xs:" + pick("gYear", "gYearMonth", "gMonth", "gMonthDay", "gDay") + "(" + gen(pick(T.DATE_TIME, T.DATE, T.STR), d) + ")";
            case INT -> pick(
                    pick("year", "month", "day", "hours", "minutes") + "-from-dateTime(" + gen(T.DATE_TIME, d) + ")",
                    pick("year", "month", "day") + "-from-date(" + gen(T.DATE, d) + ")",
                    pick("hours", "minutes") + "-from-time(" + gen(T.TIME, d) + ")",
                    pick("years", "months", "days", "hours", "minutes") + "-from-duration(" + gen(pick(T.DURATION, T.YEAR_MONTH, T.DAY_TIME), d) + ")",
                    "(" + gen(T.DAY_TIME, d) + " div " + gen(T.DAY_TIME, d) + ")",
                    "(" + gen(T.YEAR_MONTH, d) + " div " + gen(T.YEAR_MONTH, d) + ")",
                    "seconds-from-" + pick("dateTime(" + gen(T.DATE_TIME, d), "time(" + gen(T.TIME, d),
                            "duration(" + gen(pick(T.DURATION, T.DAY_TIME), d)) + ")",
                    "count(" + sequence(d) + ")");
            case NUM -> leaf(T.NUM);
            case STR -> pick(
                    "string(" + gen(pick(T.DATE_TIME, T.DATE, T.TIME, T.YEAR_MONTH, T.DAY_TIME, T.DURATION, T.G), d) + ")",
                    "string(" + gen(T.INT, d) + ")",
                    "string-join(for $v in " + sequence(d) + " return string($v), ' ')");
            case BOOL -> {
                T t = pick(T.DATE_TIME, T.DATE, T.TIME, T.YEAR_MONTH, T.DAY_TIME, T.DURATION, T.G);
                T other = random.nextInt(8) == 0 ? pick(T.DATE_TIME, T.DATE, T.DURATION, T.STR) : t;
                yield pick(
                        "(" + gen(t, d) + " " + pick("eq", "ne", "lt", "le", "gt", "ge") + " " + gen(other, d) + ")",
                        "(" + gen(t, d) + " " + pick("=", "!=", "<", ">=") + " " + gen(other, d) + ")",
                        "deep-equal(" + gen(t, d) + ", " + gen(other, d) + ")",
                        "(" + gen(T.STR, d) + " castable as xs:" + pick("dateTime", "date", "time", "duration", "yearMonthDuration",
                                "dayTimeDuration", "gYear", "gMonthDay", "dateTimeStamp") + ")",
                        "(" + gen(t, d) + " instance of xs:" + pick("dateTime", "date", "duration", "dayTimeDuration", "dateTimeStamp",
                                "anyAtomicType") + ")");
            }
        };
    }

    /** A sequence of values of one type, or a function over such a sequence. */
    private String sequence(int depth) {
        T t = pick(T.DATE_TIME, T.DATE, T.TIME, T.YEAR_MONTH, T.DAY_TIME, T.DURATION);
        StringBuilder b = new StringBuilder("(");
        int n = 1 + random.nextInt(4);
        for (int k = 0; k < n; k++) b.append(k == 0 ? "" : ", ").append(gen(random.nextInt(10) == 0 ? T.DATE : t, depth - 1));
        String items = b.append(")").toString();
        return switch (random.nextInt(8)) {
            case 0 -> "distinct-values(" + items + ")";
            case 1 -> "max(" + items + ")";
            case 2 -> "min(" + items + ")";
            case 3 -> "sum(" + items + (random.nextBoolean() ? ", xs:dayTimeDuration('PT0S')" : "") + ")";
            case 4 -> "avg(" + items + ")";
            case 5 -> "index-of(" + items + ", " + gen(t, depth - 1) + ")";
            case 6 -> "sort(" + items + ")";
            default -> items;
        };
    }

    private String zoneArgument(int depth) {
        return switch (random.nextInt(4)) {
            case 0 -> "";
            case 1 -> ", ()";
            case 2 -> ", " + gen(T.DAY_TIME, depth);
            default -> ", xs:dayTimeDuration('" + pick("PT0S", "PT14H", "-PT14H", "PT5H30M", "-PT10H", "PT15H", "PT1H0M1S", "PT0.5S") + "')";
        };
    }

    private String leaf(T type) {
        return switch (type) {
            case DATE_TIME -> random.nextInt(6) == 0 ? "current-dateTime()" : "xs:dateTime('" + pick("2000-01-01T00:00:00", "2000-02-29T23:59:59Z",
                    "1999-12-31T24:00:00", "2024-03-31T02:30:00+01:00", "1970-01-01T00:00:00.000000001Z", "0000-01-01T00:00:00Z",
                    "-0044-03-15T12:00:00-14:00", "9999-12-31T23:59:59.999+14:00", "2001-02-28T10:00:00.5-05:30", "1600-02-29T00:00:00",
                    "2000-01-01T12:00:00+12:59", "2000-13-01T00:00:00", "2001-02-29T00:00:00") + "')";
            case DATE -> random.nextInt(6) == 0 ? "current-date()" : "xs:date('" + pick("2000-01-01", "2000-02-29Z", "1999-12-31-05:00",
                    "2001-03-31", "0000-12-31", "-0001-01-01", "9999-12-31+14:00", "2004-02-29-14:00", "1970-01-01Z", "2000-02-30") + "')";
            case TIME -> random.nextInt(6) == 0 ? "current-time()" : "xs:time('" + pick("00:00:00", "24:00:00", "23:59:59.999999Z",
                    "12:30:00+05:30", "01:00:00-14:00", "13:00:00.5", "23:00:00+01:00", "10:61:00") + "')";
            case YEAR_MONTH -> "xs:yearMonthDuration('" + pick("P0M", "P1Y", "P1M", "-P1Y6M", "P11M", "P100Y", "P9999Y",
                    "P1Y13M", "PT1H") + "')";
            case DAY_TIME -> "xs:dayTimeDuration('" + pick("PT0S", "PT1S", "P1D", "-PT0.5S", "P1DT2H3M4.5S", "PT24H", "-P365D", "PT0.000000001S",
                    "P3652425D", "P1Y") + "')";
            case DURATION -> "xs:duration('" + pick("P0D", "P1Y2M3DT4H5M6.7S", "-P1M", "PT1M", "P1Y", "P12M", "-PT0S", "P1M30D", "PT") + "')";
            case G -> "xs:" + pick("gYear('2000Z')", "gYear('-0001')", "gYearMonth('2000-02')", "gMonth('--02')", "gMonth('--13')",
                    "gMonthDay('--02-29')", "gMonthDay('--04-31')", "gDay('---31+14:00')", "gDay('---01-14:00')");
            case INT -> pick("0", "1", "-1", "2", "12", "60", "9223372036854775807");
            case NUM -> pick("0", "1", "2", "-1", "0.5", "-2.5", "1.0e0", "1e300", "xs:double('INF')", "xs:double('NaN')", "xs:float('-0')",
                    "3", "7.25");
            case STR -> pick("'2000-01-01'", "'2000-01-01T00:00:00Z'", "' 12:00:00 '", "'P1D'", "'--02-29'", "'2000'", "''",
                    "'2000-01-01T25:00:00'", "'-PT0S'", "'P1Y0M'");
            case BOOL -> pick("true()", "false()");
        };
    }

    /** An IETF date of the forms F&O 3.1 §9.9.1 reads, with parts left out, out of range or misspelled now and then. */
    private String ietf() {
        StringBuilder b = new StringBuilder();
        if (random.nextInt(4) == 0) b.append(pick(" ", "\t", "\n"));
        if (random.nextBoolean()) b.append(mixed(pick("Wed", "Sunday", "thu", "Mon", "Fri", "Satur", "Tues"))).append(pick(", ", " ", ",", " ,"));
        String time = time();
        if (random.nextInt(3) == 0) {
            b.append(month()).append(separator()).append(day()).append(' ').append(time).append(' ').append(year());
        } else {
            b.append(day()).append(separator()).append(month()).append(separator()).append(year()).append(' ').append(time);
        }
        if (random.nextInt(4) == 0) b.append(pick(" ", "  ", " x", "\n"));
        return "'" + b + "'";
    }

    private String time() {
        String t = pick("0", "00", "7", "09", "23", "24", "25", "007") + ":" + pick("00", "30", "59", "60", "5");
        if (random.nextBoolean()) t += ":" + pick("00", "59", "60", "1", "05.5", "01.123456789012", "02.");
        int z = random.nextInt(6);
        if (z == 0) return t;
        String space = pick(" ", "", "  ");
        if (z <= 2) return t + space + mixed(pick("GMT", "UT", "UTC", "est", "PDT", "CET", "Z"));
        String offset = pick("+", "-") + pick("0", "5", "05", "530", "0530", "05:30", "5:00", "14", "1400", "14:01", "15", "05:", "05:0", "12345");
        if (random.nextInt(3) == 0) offset += pick("(EST)", " ( gmt )", " (CET)", " ()", "(PST");
        return t + space + offset;
    }

    private String day() { return pick("1", "01", "9", "28", "29", "30", "31", "32", "0", "001"); }

    private String month() { return mixed(pick("Jan", "Feb", "feb", "APR", "Jun", "Sep", "Dec", "Sept", "January", "Foo")); }

    private String year() { return pick("2000", "1900", "2001", "94", "00", "0070", "0000", "200", "20000", "-2000"); }

    private String separator() { return pick(" ", "-", " - ", "\t", "--", ""); }

    /** {@code s} with each letter in upper or lower case at random. */
    private String mixed(String s) {
        if (random.nextBoolean()) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            b.append(random.nextBoolean() ? Character.toUpperCase(c) : Character.toLowerCase(c));
        }
        return b.toString();
    }

    @SafeVarargs
    private <X> X pick(X... xs) { return xs[random.nextInt(xs.length)]; }
}
