package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Sequence;

import java.math.BigDecimal;
import java.util.function.ToLongFunction;

import static dev.rail8.xslt.run.Builtin.CONTEXT;
import static dev.rail8.xslt.run.Builtin.PURE;

/** The functions on dates, times and durations. */
final class Times {

    private Times() { }

    static void register(Library l) {
        l.add("fn:current-dateTime() as xs:dateTimeStamp", CONTEXT, (c, a, at) -> c.env.now());
        l.add("fn:current-date() as xs:date", CONTEXT, (c, a, at) -> retype(c.env.now(), BuiltInType.DATE));
        l.add("fn:current-time() as xs:time", CONTEXT, (c, a, at) -> retype(c.env.now(), BuiltInType.TIME));
        l.add("fn:implicit-timezone() as xs:dayTimeDuration", CONTEXT, (c, a, at) -> zone(c.env.implicitZone()));

        part(l, "dateTime", "year", YEAR);
        part(l, "dateTime", "month", MONTH);
        part(l, "dateTime", "day", DAY);
        part(l, "dateTime", "hours", HOURS);
        part(l, "dateTime", "minutes", MINUTES);
        part(l, "date", "year", YEAR);
        part(l, "date", "month", MONTH);
        part(l, "date", "day", DAY);
        part(l, "time", "hours", HOURS);
        part(l, "time", "minutes", MINUTES);
        for (String t : new String[] {"dateTime", "time"}) {
            l.add("fn:seconds-from-" + t + "(xs:" + t + "?) as xs:decimal?", PURE, (c, a, at) -> {
                if (a[0].isEmpty()) return Items.EMPTY;
                DateTimeValue d = Functions.dateTime(a[0]);
                return DecimalValue.of(BigDecimal.valueOf(d.second()).add(BigDecimal.valueOf(d.nano(), 9)).stripTrailingZeros());
            });
        }
        for (String t : new String[] {"dateTime", "date", "time"}) {
            l.add("fn:timezone-from-" + t + "(xs:" + t + "?) as xs:dayTimeDuration?", PURE, (c, a, at) -> {
                if (a[0].isEmpty()) return Items.EMPTY;
                DateTimeValue d = Functions.dateTime(a[0]);
                return d.hasTimezone() ? zone(d.timezone()) : Items.EMPTY;
            });
            BuiltInType type = BuiltInType.named(t);
            l.add("fn:adjust-" + t + "-to-timezone(xs:" + t + "?) as xs:" + t + "?", CONTEXT,
                    (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : adjust(Functions.dateTime(a[0]), c.env.implicitZone(), type, at));
            l.binary("fn:adjust-" + t + "-to-timezone(xs:" + t + "?, xs:dayTimeDuration?) as xs:" + t + "?", PURE, (c, value, zone, at) -> {
                if (value.isEmpty()) return Items.EMPTY;
                int tz = zone.isEmpty() ? DateTimeValue.NO_TIMEZONE : minutes(Functions.duration(zone), at);
                return adjust(Functions.dateTime(value), tz, type, at);
            });
        }
        l.add("fn:years-from-duration(xs:duration?) as xs:integer?", PURE, (c, a, at) -> dur(a[0], d -> d.months() / 12));
        l.add("fn:months-from-duration(xs:duration?) as xs:integer?", PURE, (c, a, at) -> dur(a[0], d -> d.months() % 12));
        l.add("fn:days-from-duration(xs:duration?) as xs:integer?", PURE, (c, a, at) -> dur(a[0], d -> d.seconds() / 86_400));
        l.add("fn:hours-from-duration(xs:duration?) as xs:integer?", PURE, (c, a, at) -> dur(a[0], d -> d.seconds() % 86_400 / 3_600));
        l.add("fn:minutes-from-duration(xs:duration?) as xs:integer?", PURE, (c, a, at) -> dur(a[0], d -> d.seconds() % 3_600 / 60));
        l.add("fn:seconds-from-duration(xs:duration?) as xs:decimal?", PURE, (c, a, at) -> {
            if (a[0].isEmpty()) return Items.EMPTY;
            DurationValue d = Functions.duration(a[0]);
            return DecimalValue.of(BigDecimal.valueOf(d.seconds() % 60).add(BigDecimal.valueOf(d.nanos(), 9)).stripTrailingZeros());
        });
        l.add("fn:dateTime(xs:date?, xs:time?) as xs:dateTime?", PURE, (c, a, at) -> {
            if (a[0].isEmpty() || a[1].isEmpty()) return Items.EMPTY;
            DateTimeValue d = Functions.dateTime(a[0]);
            DateTimeValue t = Functions.dateTime(a[1]);
            int tz = d.timezone();
            if (tz == DateTimeValue.NO_TIMEZONE) tz = t.timezone();
            else if (t.hasTimezone() && t.timezone() != tz) throw Errors.dynamic("FORG0008", "the date and the time have different timezones", at);
            return DateTimeValue.of(BuiltInType.DATE_TIME, d.year(), d.month(), d.day(), t.hour(), t.minute(), t.second(), t.nano(), tz);
        });
        l.add("fn:format-dateTime(xs:dateTime?, xs:string) as xs:string?", 0, null);
        l.add("fn:format-dateTime(xs:dateTime?, xs:string, xs:string?, xs:string?, xs:string?) as xs:string?", 0, null);
        l.add("fn:format-date(xs:date?, xs:string) as xs:string?", 0, null);
        l.add("fn:format-date(xs:date?, xs:string, xs:string?, xs:string?, xs:string?) as xs:string?", 0, null);
        l.add("fn:format-time(xs:time?, xs:string) as xs:string?", 0, null);
        l.add("fn:format-time(xs:time?, xs:string, xs:string?, xs:string?, xs:string?) as xs:string?", 0, null);
        l.add("fn:parse-ietf-date(xs:string?) as xs:dateTime?", PURE,
                (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : IetfDate.parse(Functions.str(a[0]), at));
    }

    /** The fields {@link #part} reads. */
    private static final int YEAR = 0, MONTH = 1, DAY = 2, HOURS = 3, MINUTES = 4;

    private static void part(Library l, String type, String name, int field) {
        l.unary("fn:" + name + "-from-" + type + "(xs:" + type + "?) as xs:integer?", PURE,
                (c, a, at) -> a.isEmpty() ? Items.EMPTY : IntegerValue.of(field(Functions.dateTime(a), field)));
    }

    private static int field(DateTimeValue d, int field) {
        return switch (field) {
            case YEAR -> d.year();
            case MONTH -> d.month();
            case DAY -> d.day();
            case HOURS -> d.hour();
            default -> d.minute();
        };
    }

    private static Sequence dur(Sequence s, ToLongFunction<DurationValue> f) {
        return s.isEmpty() ? Items.EMPTY : IntegerValue.of(f.applyAsLong(Functions.duration(s)));
    }

    /** The timezone of {@code minutes} as a day-time duration. */
    static DurationValue zone(int minutes) {
        return DurationValue.of(0, minutes * 60L, 0, BuiltInType.DAY_TIME_DURATION);
    }

    private static int minutes(DurationValue d, int at) {
        if (d.nanos() != 0 || d.seconds() % 60 != 0 || Math.abs(d.seconds()) > 14 * 3600) {
            throw Errors.dynamic("FODT0003", "the timezone " + d.stringValue() + " is not valid", at);
        }
        return (int) (d.seconds() / 60);
    }

    /** The date or time part of the dateTime {@code d}. */
    static DateTimeValue retype(DateTimeValue d, BuiltInType type) {
        return DateTimeValue.of(type, d.year(), d.month(), d.day(), d.hour(), d.minute(), d.second(), d.nano(), d.timezone());
    }

    /** {@code d} with the timezone {@code tz}, its instant kept when it has one, or with no timezone when tz has none. */
    static DateTimeValue adjust(DateTimeValue d, int tz, BuiltInType type, int at) {
        if (tz == DateTimeValue.NO_TIMEZONE || !d.hasTimezone()) {
            return DateTimeValue.of(type, d.year(), d.month(), d.day(), d.hour(), d.minute(), d.second(), d.nano(), tz);
        }
        int minutes = d.hour() * 60 + d.minute() - d.timezone() + tz;
        int days = Math.floorDiv(minutes, 1440);
        int m = Math.floorMod(minutes, 1440);
        try {
            if (days == 0 || type == BuiltInType.TIME) {
                return DateTimeValue.of(type, d.year(), d.month(), d.day(), m / 60, m % 60, d.second(), d.nano(), tz);
            }
            int[] ymd = DateTimeValue.civilFromDays(DateTimeValue.daysFromCivil(d.year(), d.month(), d.day()) + days);
            return DateTimeValue.of(type, ymd[0], ymd[1], ymd[2], m / 60, m % 60, d.second(), d.nano(), tz);
        } catch (IllegalArgumentException e) {
            throw Errors.dynamic("FODT0001", "the adjusted value is out of range", at);
        }
    }
}
