package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;

import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.chrono.IsoEra;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * A picture of {@code fn:format-dateTime}, {@code fn:format-date} and {@code fn:format-time}, parsed once: its literal
 * text and its variable markers. Names of months, days, eras and the half-day come from the JDK's locale data, in any
 * language the JDK has; numbers are written as {@link Numbering} writes them. The calendars are AD, CE and ISO: any
 * other calendar the specification lists is written in AD, said so in front.
 */
final class DatePicture {

    /**
     * The languages the JDK has names for, as the languages of its locales: kept as a table so that no engine lists the
     * JDK's locales, which builds and keeps every one of them. A test holds it equal to the JDK's.
     */
    static final Set<String> TABLE = Set.of((""
            + "af agq ak am ann ar as asa ast az bal bas be bem bez bg bgc bho blo bm bn bo br brx bs ca ccp ce ceb cgg "
            + "chr ckb cs csw cv cy da dav de dje doi dsb dua dyo dz ebu ee el en eo es et eu ewo fa ff fi fil fo fr "
            + "frr fur fy ga gaa gd gl gsw gu guz gv ha haw he hi hr hsb ht hu hy ia id ie ig ii is it ja jgo jmc jv ka "
            + "kab kam kde kea kgp khq ki kk kkj kl kln km kn ko kok ks ksb ksf ksh ku kw kxv ky lag lb lg lij lkt lmo "
            + "ln lo lrc lt lu luo luy lv mai mas mdf mer mfe mg mgh mgo mi mk ml mn mni mr ms mt mua my mzn naq nb nd "
            + "nds ne nl nmg nn nnh no nqo nso nus nyn oc om or os pa pcm pis pl ps pt qu raj rm rn ro rof ru rw rwk sa "
            + "sah saq sat sbp sc sd se seh ses sg shi si sk sl smn sms sn so sq sr st su sv sw syr szl ta te teo tg th "
            + "ti tk tn to tok tr tt twq tzm ug uk ur uz vai vec vi vmw vun wae wo xh xnr xog yav yi yo yrl yue za zgh "
            + "zh zu").split(" "));

    /**
     * The languages this runtime has names for: those of {@link #TABLE} when it has the JDK's locale data, and English
     * alone, which the base module carries, when it does not. A date in any other language is written in English, said
     * so in front, as for a language the JDK has no names for.
     */
    static final Set<String> LANGUAGES = ModuleLayer.boot().findModule("jdk.localedata").isPresent() ? TABLE : Set.of("en");

    /** The functions of the fn namespace that format a date with names, or can find one that does as a program runs. */
    static final Set<String> READ_NAMES = Set.of("format-date", "format-time", "format-dateTime", "function-lookup");

    /** Whether this JVM has read the names of dates through {@link #readNames}. */
    private static volatile boolean namesRead;

    /** The read of the names of dates under way or ended well, once it has started; null before, and after one that failed. */
    private static Reader reader;

    /**
     * Has the JDK read its names of months, days, eras, the half-day and zones, once in this JVM, on a platform thread of
     * its own, and waits for that thread: the JDK's first read of them, when it meets the end of the stack, leaves them
     * unusable for the life of the JVM, and the compiler that calls this may be deep in its stack. The compiler calls it
     * as it binds a function of {@link #READ_NAMES}, so that a program that may format a date has them before it runs,
     * and a program that binds none of them, which never formats a date, keeps none of them. Callers at once wait for the
     * one thread. The names count as read only once the thread has ended well. CANCELLED ({@link Limit}) when the caller
     * is interrupted while it waits: the thread finishes for the next caller. A read that fails is INTERNAL, its message
     * naming the failure's class and message, and the next caller starts a read again.
     */
    static void readNames() {
        readNames(read);
    }

    /** The read {@link #readNames()} makes: the JDK's, which a test may replace with one that fails. */
    static volatile Runnable read = DatePicture::readJdk;

    /** {@link #readNames}, with {@code read} as the read a thread this call starts makes. */
    static void readNames(Runnable read) {
        if (namesRead) return;
        Reader r = reader(read);
        try {
            r.thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Limit("CANCELLED", "the run was cancelled");
        }
        if (r.failure != null) {
            forget(r);
            throw new Limit("INTERNAL", "the JDK could not read the names of dates: " + r.failure);
        }
        namesRead = true;
    }

    /** The read under way or ended well, or one this call starts, which makes {@code read}. */
    private static synchronized Reader reader(Runnable read) {
        if (reader == null) {
            Reader r = new Reader(read);
            r.thread.start();
            reader = r;
        }
        return reader;
    }

    /** Forgets {@code r}, a read that failed, so that the next caller starts another. */
    private static synchronized void forget(Reader r) {
        if (reader == r) reader = null;
    }

    /** The JDK's read of its names of months, days, eras, the half-day and zones. */
    static void readJdk() {
        var _ = Month.JANUARY.getDisplayName(TextStyle.FULL, Locale.ROOT)
                + DayOfWeek.MONDAY.getDisplayName(TextStyle.FULL, Locale.ROOT)
                + IsoEra.CE.getDisplayName(TextStyle.SHORT, Locale.ROOT)
                + java.text.DateFormatSymbols.getInstance(Locale.ROOT).getAmPmStrings()[0]
                + DateTimeFormatter.ofPattern("zzz", Locale.ROOT).format(ZonedDateTime.ofInstant(Instant.EPOCH, ZoneId.of("Europe/London")));
    }

    /** A read of the names of dates on a platform thread of its own, and what it failed with, if it failed. */
    private static final class Reader implements Runnable {
        private final Runnable read;
        private final Thread thread = Thread.ofPlatform().name("rail8-xslt-date-names").unstarted(this);
        private Throwable failure;

        private Reader(Runnable read) {
            this.read = read;
        }

        @Override
        public void run() {
            try {
                read.run();
            } catch (RuntimeException | Error e) {
                failure = e;
            }
        }
    }

    /** Whether this JVM has read the names of dates. */
    static boolean namesRead() {
        return namesRead;
    }

    /** The calendars the specification names; an unprefixed name must be one of them. */
    private static final Set<String> CALENDARS = Set.of("AD", "AH", "AME", "AM", "AP", "AS", "BE", "CB", "CE", "CL", "CS", "EE",
            "FE", "ISO", "JE", "KE", "KY", "ME", "MS", "NS", "OS", "RS", "SE", "SH", "SS", "TE", "VE", "VS");

    private static final String COMPONENTS = "YMDdFWwHhPmsfZzCE";
    private static final String DATE_ONLY = "YMDdFWwE";
    private static final String TIME_ONLY = "HhPmsf";
    private static final String NAMED = "MFPEC";

    private static final int NUMBER = 0;
    private static final int NAME = 1;
    private static final int MILITARY = 2;

    /**
     * One variable marker: its component, its presentation (a number in the sequence of {@code picture}, a name in
     * {@code letterCase}, or a military timezone), the token it was written with, whether a timezone is written in the
     * traditional style ({@code second}), and its width; -1 is no width.
     */
    private record Marker(char component, int presentation, Numbering.Picture picture, int letterCase, String token,
            boolean second, int min, int max) { }

    /** The literal strings and markers, in order. */
    private final Object[] parts;

    /** The characters the markers' minimum widths ask for, together. */
    final long widths;

    private DatePicture(Object[] parts) {
        this.parts = parts;
        long w = 0;
        for (Object part : parts) if (part instanceof Marker m && m.min > 0) w += m.min;
        this.widths = w;
    }

    /** The picture {@code p}; FOFD1340 when its syntax is wrong. */
    static DatePicture parse(String p, int at) {
        List<Object> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        int i = 0;
        while (i < p.length()) {
            char c = p.charAt(i);
            if (c == '[' && i + 1 < p.length() && p.charAt(i + 1) == '[' || c == ']' && i + 1 < p.length() && p.charAt(i + 1) == ']') {
                text.append(c);
                i += 2;
            } else if (c == ']') {
                throw bad(p, "has a ']' that closes no marker", at);
            } else if (c == '[') {
                int close = p.indexOf(']', i);
                if (close < 0) throw bad(p, "has a '[' with no ']'", at);
                if (!text.isEmpty()) {
                    parts.add(text.toString());
                    text.setLength(0);
                }
                parts.add(marker(p, p.substring(i + 1, close), at));
                i = close + 1;
            } else {
                text.append(c);
                i++;
            }
        }
        if (!text.isEmpty()) parts.add(text.toString());
        return new DatePicture(parts.toArray());
    }

    private static XdmError bad(String picture, String why, int at) {
        return XdmError.at("FOFD1340", "the picture '" + picture + "' " + why, at);
    }

    private static Marker marker(String p, String raw, int at) {
        StringBuilder b = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) if (!XmlChars.isSpace(raw.charAt(i))) b.append(raw.charAt(i));
        String s = b.toString();
        if (s.isEmpty() || COMPONENTS.indexOf(s.charAt(0)) < 0) throw bad(p, "has a marker with no component it knows", at);
        char component = s.charAt(0);
        String rest = s.substring(1);
        int min = -1;
        int max = -1;
        int comma = rest.lastIndexOf(',');
        if (comma >= 0) {
            String w = rest.substring(comma + 1);
            rest = rest.substring(0, comma);
            int dash = w.indexOf('-');
            min = width(dash < 0 ? w : w.substring(0, dash), p, at);
            max = dash < 0 ? -1 : width(w.substring(dash + 1), p, at);
            if (max > 0 && min > max) throw bad(p, "has a maximum width less than its minimum", at);
        }
        String first = rest;
        String second = null;
        if (rest.length() > 1 && "atco".indexOf(rest.charAt(rest.length() - 1)) >= 0) {
            first = rest.substring(0, rest.length() - 1);
            second = rest.substring(rest.length() - 1);
        }
        boolean ordinal = "o".equals(second);
        if (component == 'f') {
            String token = first.isEmpty() || !hasDigit(first) ? "1" : first;
            fractionPattern(token, min, max, p, at);
            return new Marker(component, NUMBER, null, 0, token, false, min, max);
        }
        if ((component == 'Z' || component == 'z') && first.equals("Z")) {
            return new Marker(component, MILITARY, null, 0, first, false, min, max);
        }
        if (first.equals("N") || first.equals("n") || first.equals("Nn")) {
            if (NAMED.indexOf(component) >= 0 || component == 'Z' || component == 'z') {
                int letterCase = first.equals("N") ? Numbering.UPPER : first.equals("n") ? Numbering.LOWER : Numbering.TITLE;
                return new Marker(component, NAME, null, letterCase, first, false, min, max);
            }
            first = "";
        }
        if (component == 'Z' || component == 'z') {
            // with no digits, a width of at most four (the maximum, else the minimum) picks an offset with no separator:
            // hours alone up to two, hours and minutes up to four
            if (!hasDigit(first)) {
                int w = max > 0 ? max : min;
                first = w <= 0 || w >= 5 ? "01:01" : w <= 2 ? (min >= 2 ? "01" : "1") : min >= 4 ? "0001" : "001";
            }
            Numbering.Digits.parse(first, "FOFD1340", at);
            return new Marker(component, NUMBER, null, 0, first, "t".equals(second), min, max);
        }
        if (first.isEmpty() || !hasDigit(first) && Numbering.Picture.known(first, ordinal, null) == null) {
            if (NAMED.indexOf(component) >= 0 && component != 'M') {
                return new Marker(component, NAME, null, Numbering.LOWER, "n", false, min, max);
            }
            first = component == 'm' || component == 's' ? "01" : "1";
        }
        Numbering.Picture picture = Numbering.Picture.token(first, ordinal, null, "FOFD1340", at);
        return new Marker(component, NUMBER, picture, 0, first, false, min, max);
    }

    private static boolean hasDigit(String s) {
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            if (Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER) return true;
            i += Character.charCount(c);
        }
        return false;
    }

    /** A width: a positive number, or {@code *} for none as 0. */
    private static int width(String w, String p, int at) {
        if (w.equals("*")) return 0;
        if (w.isEmpty() || w.length() > 6) throw bad(p, "has a width that is not a number", at);
        for (int i = 0; i < w.length(); i++) if (w.charAt(i) < '0' || w.charAt(i) > '9') throw bad(p, "has a width that is not a number", at);
        int n = Integer.parseInt(w);
        if (n < 1) throw bad(p, "has a width less than one", at);
        return n;
    }

    /**
     * {@code d} written by this picture, its components in {@code language} (null for the default), {@code calendar} (null
     * for the default, an EQName or a lexical QName whose prefix {@code namespaces} resolves) and {@code place} (null for
     * none: an IANA timezone moves a value that has a timezone to that zone's offset).
     */
    String format(DateTimeValue d, String language, String calendar, String place, UnaryOperator<String> namespaces, int at) {
        String cal = calendar(calendar, namespaces, at);
        StringBuilder b = new StringBuilder();
        String lang = Numbering.language(language);
        if (!LANGUAGES.contains(lang)) {
            b.append("[Language: en]");
            lang = "en";
        }
        if (cal == null) {
            b.append("[Calendar: AD]");
            cal = "AD";
        }
        Locale locale = Locale.forLanguageTag(lang);
        Value v = new Value(d, place);
        for (Object part : parts) {
            if (part instanceof String s) b.append(s);
            else b.append(component((Marker) part, v, lang, locale, cal, at));
        }
        return b.toString();
    }

    /** The calendar named, as its designator; null for one the engine does not have. FOFD1340 when it is not a name. */
    private static String calendar(String calendar, UnaryOperator<String> namespaces, int at) {
        if (calendar == null) return "AD";
        String s = XmlChars.trim(calendar);
        QName q;
        if (s.startsWith("Q{") || s.indexOf(':') < 0) {
            q = DecimalFormats.eqName(s, null);
        } else {
            q = DecimalFormats.eqName(s, namespaces);
        }
        if (q == null) throw XdmError.at("FOFD1340", "the calendar '" + calendar + "' is not a name", at);
        if (!q.uri().isEmpty()) return null;
        if (!CALENDARS.contains(q.local())) throw XdmError.at("FOFD1340", "there is no calendar '" + calendar + "'", at);
        return q.local().equals("AD") || q.local().equals("CE") || q.local().equals("ISO") ? q.local() : null;
    }

    /** The fields of the value to write, moved to the timezone of the place when it names one. */
    private static final class Value {
        final DateTimeValue d;
        final BuiltInType type;
        final int year;
        final int month;
        final int day;
        final int hour;
        final int minute;
        final int timezone;
        final ZoneId zone;

        Value(DateTimeValue d, String place) {
            this.d = d;
            this.type = d.type().primitive();
            ZoneId z = null;
            if (place != null && place.indexOf('/') > 0) {
                try {
                    z = ZoneId.of(place);
                } catch (java.time.DateTimeException e) {
                    z = null;
                }
            }
            ZonedDateTime t = null;
            if (z != null && d.hasTimezone() && type != BuiltInType.TIME) {
                try {
                    t = Instant.ofEpochSecond(d.epochSeconds()).atZone(z);
                } catch (java.time.DateTimeException beyondTheLastYear) {
                    // a value the place's offset moves past the years the JDK keeps is written where it is
                    z = null;
                }
            }
            this.zone = z;
            if (t != null) {
                year = t.getYear();
                month = t.getMonthValue();
                day = t.getDayOfMonth();
                hour = t.getHour();
                minute = t.getMinute();
                timezone = t.getOffset().getTotalSeconds() / 60;
            } else {
                year = d.year();
                month = d.month();
                day = d.day();
                hour = d.hour();
                minute = d.minute();
                timezone = d.timezone();
            }
        }

        LocalDate date() { return LocalDate.of(year, month, day); }
    }

    private static String component(Marker m, Value v, String lang, Locale locale, String cal, int at) {
        char c = m.component;
        if (v.type == BuiltInType.DATE && TIME_ONLY.indexOf(c) >= 0 || v.type == BuiltInType.TIME && DATE_ONLY.indexOf(c) >= 0) {
            throw XdmError.at("FOFD1350", "a " + v.type.local() + " has no component [" + c + "]", at);
        }
        return switch (c) {
            case 'f' -> pad(fraction(v.d.nano(), m), m.min);
            case 'Z', 'z' -> pad(zone(m, v, locale), m.min);
            case 'Y' -> {
                long year = Math.abs((long) v.year);
                int n = m.max > 0 ? m.max : m.picture.kind() == Numbering.DIGITS && m.picture.digits().total() >= 2
                        ? m.picture.digits().total() : 0;
                if (n > 0 && n < 18) year %= pow10(n);
                yield number(year, m, lang);
            }
            case 'M' -> m.presentation == NAME ? name(Month.of(v.month).getDisplayName(TextStyle.FULL, locale), m, locale)
                    : number(v.month, m, lang);
            case 'D' -> number(v.day, m, lang);
            case 'd' -> number(v.date().getDayOfYear(), m, lang);
            case 'F' -> m.presentation == NAME
                    ? name(v.date().getDayOfWeek().getDisplayName(TextStyle.FULL, locale), m, locale)
                    : number(v.date().getDayOfWeek().getValue(), m, lang);
            case 'W' -> number(v.date().get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), m, lang);
            case 'w' -> number(weekInMonth(v.date()), m, lang);
            case 'H' -> number(v.hour, m, lang);
            case 'h' -> number(v.hour % 12 == 0 ? 12 : v.hour % 12, m, lang);
            case 'P' -> name(java.text.DateFormatSymbols.getInstance(locale).getAmPmStrings()[v.hour < 12 ? 0 : 1], m, locale);
            case 'm' -> number(v.minute, m, lang);
            case 's' -> number(v.d.second(), m, lang);
            case 'C' -> name(cal, m, locale);
            case 'E' -> name(era(v.year, cal, locale), m, locale);
            default -> throw new IllegalStateException("no component " + c);
        };
    }

    private static long pow10(int n) {
        long p = 1;
        for (int i = 0; i < n; i++) p *= 10;
        return p;
    }

    private static String era(int year, String cal, Locale locale) {
        return switch (cal) {
            case "ISO" -> year < 0 ? "-" : "";
            case "CE" -> year > 0 ? "CE" : "BCE";
            default -> (year > 0 ? IsoEra.CE : IsoEra.BCE).getDisplayName(TextStyle.SHORT, locale);
        };
    }

    /** A number in the marker's presentation, adjusted to its minimum width. */
    private static String number(long value, Marker m, String lang) {
        Numbering.Picture p = m.picture;
        if (m.min > 0 && p.kind() == Numbering.DIGITS && p.digits().positions().length == 0 && p.digits().mandatory() < m.min) {
            Numbering.Digits d = p.digits();
            p = new Numbering.Picture(Numbering.DIGITS, 0, new Numbering.Digits(d.zero(), m.min, Math.max(d.total(), m.min), 0, 0,
                    d.positions(), d.separators()), p.ordinal(), p.variant());
        }
        String s = p.format(BigInteger.valueOf(value), lang);
        return p.kind() == Numbering.DIGITS ? s : pad(s, m.min);
    }

    /** A name in the marker's case, abbreviated to its maximum width and padded to its minimum. */
    private static String name(String full, Marker m, Locale locale) {
        String s = switch (m.letterCase) {
            case Numbering.UPPER -> full.toUpperCase(locale);
            case Numbering.TITLE -> full.isEmpty() ? full
                    : full.substring(0, full.offsetByCodePoints(0, 1)).toUpperCase(locale) + full.substring(full.offsetByCodePoints(0, 1)).toLowerCase(locale);
            default -> full.toLowerCase(locale);
        };
        int length = s.codePointCount(0, s.length());
        if (m.max > 0 && length > m.max) {
            int keep = Math.max(Math.min(3, m.max), m.min);
            s = s.substring(0, s.offsetByCodePoints(0, Math.min(keep, m.max)));
        }
        return pad(s, m.min);
    }

    private static String pad(String s, int min) {
        int length = s.codePointCount(0, s.length());
        return min <= length ? s : s + " ".repeat(min - length);
    }

    /**
     * The token of fractional seconds as the width adjusts it, reversed and parsed: [mandatory digits, all digit signs]
     * of the adjusted token in the first two slots of the result's pattern. FOFD1340 when the reversed token is not a
     * decimal digit pattern.
     */
    private static Numbering.Digits fractionPattern(String token, int min, int max, String p, int at) {
        int[] cps = token.codePoints().toArray();
        int zero = '0';
        int mandatory = 0;
        int signs = 0;
        for (int c : cps) {
            if (Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER) {
                zero = c - Character.digit(c, 10);
                mandatory++;
                signs++;
            } else if (c == '#') {
                signs++;
            }
        }
        StringBuilder t = new StringBuilder();
        if (min > mandatory) {
            int need = min - mandatory;
            for (int c : cps) {
                if (c == '#' && need > 0) {
                    t.appendCodePoint(zero);
                    need--;
                } else {
                    t.appendCodePoint(c);
                }
            }
            for (; need > 0; need--) t.appendCodePoint(zero);
            signs = Math.max(signs, min);
        } else {
            t.append(token);
        }
        for (; max > 0 && signs < max; signs++) t.append('#');
        String reversed = new StringBuilder(t).reverse().toString();
        try {
            return Numbering.Digits.parse(reversed, "FOFD1340", at);
        } catch (XdmError e) {
            throw bad(p, "has a fractional seconds token that is not valid", at);
        }
    }

    /** Fractional seconds, {@code nano} billionths, written as the marker says. */
    private static String fraction(int nano, Marker m) {
        String digits = nano == 0 ? "0" : stripZeros("0".repeat(9 - Integer.toString(nano).length()) + nano);
        String token = m.token;
        boolean width = m.min >= 0;
        if (!width && token.codePointCount(0, token.length()) == 1) token += "#".repeat(digits.length() - 1);
        Numbering.Digits d = fractionPattern(token, width ? m.min : -1, width ? m.max : -1, "", -1);
        String reversedValue = new StringBuilder(digits).reverse().toString();
        String s = d.format(new BigInteger(reversedValue).toString());
        int[] out = new StringBuilder(s).reverse().codePoints().toArray();
        int limit = width && m.max <= 0 ? Integer.MAX_VALUE : d.total();
        StringBuilder r = new StringBuilder();
        int count = 0;
        for (int c : out) {
            boolean digit = c >= d.zero() && c <= d.zero() + 9;
            if (digit && count == limit) break;
            if (digit) count++;
            r.appendCodePoint(c);
        }
        // drop a separator left at the end, and zeros past the mandatory digits
        while (!r.isEmpty()) {
            int last = r.codePointBefore(r.length());
            boolean digit = last >= d.zero() && last <= d.zero() + 9;
            if (digit && (last != d.zero() || count <= d.mandatory())) break;
            if (digit) count--;
            r.setLength(r.length() - Character.charCount(last));
        }
        return r.toString();
    }

    private static String stripZeros(String s) {
        int end = s.length();
        while (end > 1 && s.charAt(end - 1) == '0') end--;
        return s.substring(0, end);
    }

    /** A timezone as the marker says; none when the value has none, but {@code J} as a military timezone. */
    private static String zone(Marker m, Value v, Locale locale) {
        if (v.timezone == DateTimeValue.NO_TIMEZONE) return m.presentation == MILITARY ? "J" : "";
        int tz = v.timezone;
        if (m.presentation == MILITARY) {
            if (tz % 60 == 0 && Math.abs(tz) <= 720) {
                int h = tz / 60;
                return String.valueOf(h == 0 ? 'Z' : h > 0 ? "ABCDEFGHIKLM".charAt(h - 1) : "NOPQRSTUVWXY".charAt(-h - 1));
            }
            return offset(tz, "01:01", false);
        }
        if (m.presentation == NAME) {
            String name = zoneName(v, locale);
            if (name != null) return name;
            return (m.component == 'z' ? "GMT" : "") + offset(tz, "01:01", false);
        }
        return (m.component == 'z' ? "GMT" : "") + offset(tz, m.token, m.second);
    }

    /** The name of the value's timezone: the place's when it names one, else the North American name of its offset. */
    private static String zoneName(Value v, Locale locale) {
        if (v.zone != null && v.type != BuiltInType.TIME) {
            ZonedDateTime t = Instant.ofEpochSecond(v.d.epochSeconds()).atZone(v.zone);
            String s = DateTimeFormatter.ofPattern("zzz", locale).format(t);
            if (!s.startsWith("GMT") || t.getOffset().equals(ZoneOffset.UTC)) return s;
        }
        return switch (v.timezone) {
            case -600 -> "HST";
            case -300 -> "EST";
            case 0 -> "GMT";
            case 330 -> "IST";
            default -> null;
        };
    }

    /** The offset {@code tz} in minutes, in the format of the numeric token {@code token}. */
    private static String offset(int tz, String token, boolean zulu) {
        if (tz == 0 && zulu) return "Z";
        int[] cps = token.codePoints().toArray();
        int zero = '0';
        int before = 0;
        int after = 0;
        int separator = -1;
        for (int c : cps) {
            if (Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER || c == '#') {
                if (c != '#') zero = c - Character.digit(c, 10);
                if (separator < 0) before++;
                else after++;
            } else if (separator < 0) {
                separator = c;
            }
        }
        int hours = Math.abs(tz) / 60;
        int minutes = Math.abs(tz) % 60;
        StringBuilder b = new StringBuilder(tz < 0 ? "-" : "+");
        if (separator >= 0) {
            digits(b, hours, before, zero);
            b.appendCodePoint(separator);
            digits(b, minutes, 2, zero);
        } else if (before <= 2) {
            digits(b, hours, before, zero);
            if (minutes != 0) {
                b.append(':');
                digits(b, minutes, 2, zero);
            }
        } else {
            digits(b, hours, before - 2, zero);
            digits(b, minutes, 2, zero);
        }
        return b.toString();
    }

    private static void digits(StringBuilder b, int n, int width, int zero) {
        String s = Integer.toString(n);
        for (int i = s.length(); i < width; i++) b.appendCodePoint(zero);
        for (int i = 0; i < s.length(); i++) b.appendCodePoint(zero + s.charAt(i) - '0');
    }

    /**
     * The week of the month of {@code d}, weeks running Monday to Sunday: week 1 is the first that holds a Thursday of the
     * month, and the days before it are in the last week of the month before. The days after the month's last Thursday
     * stay in its last week, as Saxon and the W3C test suites count them.
     */
    static int weekInMonth(LocalDate d) {
        int first = d.withDayOfMonth(1).getDayOfWeek().getValue();
        if (first > 4 && first + d.getDayOfMonth() <= 8) return weekInMonth(d.withDayOfMonth(1).minusDays(1));
        return (d.getDayOfMonth() + first - 2) / 7 + (first < 5 ? 1 : 0);
    }
}
