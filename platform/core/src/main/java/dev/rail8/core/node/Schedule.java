package dev.rail8.core.node;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The schedule of an input's rounds, the flow's {@code from.schedule} block: its regular slots, the times the schedule names. A
 * round consumes every regular slot up to its start, and the next regular slot is always after the last one consumed, so no slot
 * runs twice, also after a run now or a database clock that stepped back. Pure: every instant comes from the caller, which reads
 * it from the database.
 *
 * <p>Two forms, exactly one in a block:
 * <ul>
 *   <li>{@code {every: 30s}}: the flow's duration format, from 1s to 744h. The slots are the last consumed slot plus whole
 *       periods: the deploy that writes the schedule sets the last slot one period before its own time, so the first slot is that
 *       deploy's time and the grid never moves after it.</li>
 *   <li>{@code {at: ["06:00", "18:30"], days: [mon, fri], zone: Europe/Prague}}: 1 to 48 distinct {@code HH:mm}, the days every
 *       day when absent, an IANA zone, required. Each listed time on each listed day is resolved in the zone: a time in a
 *       daylight-saving gap becomes the first instant after the gap, a time that occurs twice its first instant, and times that
 *       resolve to the same instant are one slot.</li>
 * </ul>
 *
 * @since 0.1
 */
public sealed interface Schedule permits Schedule.Every, Schedule.At {

    /** The shortest {@code every}. */
    Duration MIN_EVERY = Duration.ofSeconds(1);
    /** The longest {@code every}: 31 days. */
    Duration MAX_EVERY = Duration.ofHours(744);
    /** The most times an {@code at} lists. */
    int MAX_AT = 48;

    /** The first regular slot after {@code lastSlot}. */
    Instant next(Instant lastSlot);

    /**
     * What a regular round that starts at {@code start} consumes: the last regular slot after {@code lastSlot} and at or before
     * {@code start}, or {@code lastSlot} when there is none.
     */
    Instant consumed(Instant lastSlot, Instant start);

    /**
     * The last slot a deploy that writes this schedule at {@code deployedAt} records: one period before it for {@code every}, so
     * the first slot is the deploy's time and runs at once; the deploy's time itself for {@code at}, so the first slot is the next
     * listed time after it.
     */
    Instant anchor(Instant deployedAt);

    /** The block as canonical JSON text: two blocks of the same slots have the same text, and {@link #parse(Map)} reads it back once parsed. */
    String canonical();

    /**
     * The block of a flow, as its parsed document holds it.
     *
     * @throws IllegalArgumentException naming what is wrong, for a block that is not exactly one valid form
     */
    static Schedule parse(Map<String, ?> block) {
        Objects.requireNonNull(block, "schedule");
        for (String key : block.keySet()) {
            if (!Set.of("every", "at", "days", "zone").contains(key)) {
                throw new IllegalArgumentException("schedule." + key + ": not a key of a schedule (every, or at with days and zone)");
            }
        }
        boolean every = block.containsKey("every");
        boolean at = block.containsKey("at");
        if (every == at) throw new IllegalArgumentException("schedule: exactly one of every and at");
        if (every) {
            if (block.containsKey("zone") || block.containsKey("days")) {
                throw new IllegalArgumentException("schedule: zone and days go with at, never with every");
            }
            return Every.of(text(block.get("every"), "schedule.every"));
        }
        if (!block.containsKey("zone")) throw new IllegalArgumentException("schedule.zone: required with at, an IANA zone such as Europe/Prague");
        Object days = block.get("days");
        return At.of(strings(block.get("at"), "schedule.at"), days == null ? null : strings(days, "schedule.days"), text(block.get("zone"), "schedule.zone"));
    }

    /**
     * The slots of {@code every}: the last consumed slot plus whole periods.
     *
     * @param period from {@link #MIN_EVERY} to {@link #MAX_EVERY}
     * @since 0.1
     */
    record Every(Duration period) implements Schedule {

        public Every {
            Objects.requireNonNull(period, "period");
            if (period.compareTo(MIN_EVERY) < 0 || period.compareTo(MAX_EVERY) > 0) {
                throw new IllegalArgumentException("schedule.every: from 1s to 744h, was " + period);
            }
        }

        private static final Pattern DURATION = Pattern.compile("(\\d{1,12})(ms|s|m|h)");

        /** The flow's duration format: {@code <n>ms}, {@code <n>s}, {@code <n>m} or {@code <n>h}. */
        static Every of(String text) {
            var m = DURATION.matcher(text);
            if (!m.matches()) throw new IllegalArgumentException("schedule.every: a duration such as 30s (<n>ms, <n>s, <n>m, <n>h), was '" + text + "'");
            long n = Long.parseLong(m.group(1));
            return new Every(switch (m.group(2)) {
                case "ms" -> Duration.ofMillis(n);
                case "s" -> Duration.ofSeconds(n);
                case "m" -> Duration.ofMinutes(n);
                default -> Duration.ofHours(n);
            });
        }

        @Override public Instant next(Instant lastSlot) {
            return lastSlot.plus(period);
        }

        @Override public Instant anchor(Instant deployedAt) {
            return deployedAt.minus(period);
        }

        @Override public Instant consumed(Instant lastSlot, Instant start) {
            if (!start.isAfter(lastSlot)) return lastSlot;
            return lastSlot.plus(period.multipliedBy(Duration.between(lastSlot, start).dividedBy(period)));
        }

        @Override public String canonical() {
            long ms = period.toMillis();
            String text = ms % 3_600_000 == 0 ? ms / 3_600_000 + "h" : ms % 60_000 == 0 ? ms / 60_000 + "m" : ms % 1000 == 0 ? ms / 1000 + "s" : ms + "ms";
            return "{\"every\":\"" + text + "\"}";
        }
    }

    /**
     * The slots of {@code at}: each time on each day, in the zone.
     *
     * @param times 1 to {@link #MAX_AT} distinct times, whole minutes
     * @param days at least one
     * @param zone an IANA zone
     * @since 0.1
     */
    record At(SortedSet<LocalTime> times, Set<DayOfWeek> days, ZoneId zone) implements Schedule {

        private static final Pattern TIME = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");
        private static final List<String> DAYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");
        /** A week and a day either side: the days among which the next slot after an instant, or the last before it, lies. */
        private static final int SPAN = 9;

        /** Copies both sets, which stay unmodifiable. */
        public At {
            times = Collections.unmodifiableSortedSet(new TreeSet<>(times));
            if (days.isEmpty()) throw new IllegalArgumentException("schedule.days: at least one day");
            days = Collections.unmodifiableSet(EnumSet.copyOf(days));
            Objects.requireNonNull(zone, "zone");
            if (times.isEmpty() || times.size() > MAX_AT) throw new IllegalArgumentException("schedule.at: 1 to " + MAX_AT + " times, was " + times.size());
            for (LocalTime t : times) {
                if (t.getSecond() != 0 || t.getNano() != 0) throw new IllegalArgumentException("schedule.at: whole minutes, was " + t);
            }
        }

        static At of(List<String> times, List<String> days, String zone) {
            SortedSet<LocalTime> parsed = new TreeSet<>();
            for (String t : times) {
                if (!TIME.matcher(t).matches()) throw new IllegalArgumentException("schedule.at: \"HH:mm\" from 00:00 to 23:59, was '" + t + "'");
                if (!parsed.add(LocalTime.parse(t))) throw new IllegalArgumentException("schedule.at: '" + t + "' is listed twice");
            }
            if (parsed.isEmpty()) throw new IllegalArgumentException("schedule.at: at least one time");
            Set<DayOfWeek> on = EnumSet.allOf(DayOfWeek.class);
            if (days != null) {
                on = EnumSet.noneOf(DayOfWeek.class);
                for (String d : days) {
                    int n = DAYS.indexOf(d);
                    if (n < 0) throw new IllegalArgumentException("schedule.days: one of " + DAYS + ", was '" + d + "'");
                    if (!on.add(DayOfWeek.of(n + 1))) throw new IllegalArgumentException("schedule.days: '" + d + "' is listed twice");
                }
                if (on.isEmpty()) throw new IllegalArgumentException("schedule.days: at least one day, or none given for every day");
            }
            if (!ZoneId.getAvailableZoneIds().contains(zone)) {
                throw new IllegalArgumentException("schedule.zone: an IANA zone such as Europe/Prague, was '" + zone + "'");
            }
            return new At(parsed, on, ZoneId.of(zone));
        }

        @Override public Instant next(Instant lastSlot) {
            LocalDate from = lastSlot.atZone(zone).toLocalDate().minusDays(1);
            Instant best = null;
            for (int d = 0; d < SPAN; d++) {
                for (Instant slot : slots(from.plusDays(d))) {
                    if (slot.isAfter(lastSlot) && (best == null || slot.isBefore(best))) best = slot;
                }
                if (best != null) return best;   // a later day's slots are all later than this one's
            }
            throw new IllegalStateException("no slot of " + this + " within a week after " + lastSlot);
        }

        @Override public Instant anchor(Instant deployedAt) {
            return deployedAt;
        }

        @Override public Instant consumed(Instant lastSlot, Instant start) {
            LocalDate to = start.atZone(zone).toLocalDate().plusDays(1);
            Instant best = lastSlot;
            for (int d = 0; d < SPAN; d++) {
                for (Instant slot : slots(to.minusDays(d))) {
                    if (slot.isAfter(best) && !slot.isAfter(start)) best = slot;
                }
                if (best.isAfter(lastSlot)) return best;   // an earlier day's slots are all earlier than this one's
            }
            return best;
        }

        /** The slots of {@code date}: none on a day not listed. */
        private List<Instant> slots(LocalDate date) {
            if (!days.contains(date.getDayOfWeek())) return List.of();
            ZoneRules rules = zone.getRules();
            List<Instant> slots = new ArrayList<>(times.size());
            for (LocalTime t : times) {
                LocalDateTime local = LocalDateTime.of(date, t);
                if (rules.getValidOffsets(local).isEmpty()) {   // in a gap: the first instant after it
                    ZoneOffsetTransition gap = Objects.requireNonNull(rules.getTransition(local));
                    slots.add(gap.getInstant());
                } else {   // the earlier offset of an overlap: the first instant
                    slots.add(local.atZone(zone).toInstant());
                }
            }
            return slots;
        }

        /** No value needs escaping: times are digits and a colon, days are letters, and an IANA zone id is letters, digits, {@code /_+-}. */
        @Override public String canonical() {
            DateTimeFormatter hm = DateTimeFormatter.ofPattern("HH:mm");
            StringJoiner at = new StringJoiner("\",\"", "[\"", "\"]");
            for (LocalTime t : times) at.add(t.format(hm));
            StringJoiner on = new StringJoiner("\",\"", "[\"", "\"]");
            for (DayOfWeek d : days) on.add(DAYS.get(d.getValue() - 1));
            return "{\"at\":" + at + ",\"days\":" + on + ",\"zone\":\"" + zone.getId() + "\"}";
        }
    }

    private static String text(Object value, String key) {
        if (!(value instanceof String s)) throw new IllegalArgumentException(key + ": a string, was " + value);
        return s;
    }

    private static List<String> strings(Object value, String key) {
        if (!(value instanceof List<?> items)) throw new IllegalArgumentException(key + ": a list, was " + value);
        List<String> out = new ArrayList<>();
        for (Object o : items) out.add(text(o, key));
        return out;
    }
}
