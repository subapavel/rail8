package dev.rail8.core.node;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The regular slots of a schedule of rounds: the grid of {@code every}, the listed times of {@code at}, and its daylight-saving cases. */
class ScheduleTest {

    static final Instant T = Instant.parse("2026-12-04T10:00:00Z");

    static Schedule every(String period) {
        return Schedule.parse(Map.of("every", period));
    }

    static Schedule at(List<String> times, List<String> days, String zone) {
        return Schedule.parse(days == null ? Map.of("at", times, "zone", zone) : Map.of("at", times, "days", days, "zone", zone));
    }

    static Instant i(String text) {
        return Instant.parse(text);
    }

    // --- every

    @Test
    void everySlotIsTheLastOnePlusWholePeriods() {
        Schedule s = every("30s");
        assertEquals(T.plusSeconds(30), s.next(T));
        assertEquals(T, s.consumed(T, T.plusSeconds(29)), "no slot after the last one yet: nothing more consumed");
        assertEquals(T.plusSeconds(30), s.consumed(T, T.plusSeconds(30)));
        assertEquals(T.plusSeconds(90), s.consumed(T, T.plusSeconds(119)), "an outage's elapsed slots are consumed by one round, on the grid");
        assertEquals(T, s.consumed(T, T.minusSeconds(5)), "a start before the last slot (a database clock stepped back) consumes nothing");
    }

    @Test
    void everyTakesOneSecondTo744HoursInTheFlowsDurationFormat() {
        assertEquals(Duration.ofMillis(1500), ((Schedule.Every) every("1500ms")).period());
        every("1s");
        every("744h");
        assertThrows(IllegalArgumentException.class, () -> every("999ms"));
        assertThrows(IllegalArgumentException.class, () -> every("745h"));
        assertThrows(IllegalArgumentException.class, () -> every("0s"));
        assertThrows(IllegalArgumentException.class, () -> every("PT30S"));
    }

    // --- at

    @Test
    void atRunsAtEachListedTimeOnEachListedDayInTheZone() {
        Schedule s = at(List.of("18:30", "06:00"), null, "Europe/Prague");
        // 2026-12-04 is a Friday; Prague is UTC+1 in December
        assertEquals(i("2026-12-04T17:30:00Z"), s.next(i("2026-12-04T05:00:00Z")));
        assertEquals(i("2026-12-05T05:00:00Z"), s.next(i("2026-12-04T17:30:00Z")));
        assertEquals(i("2026-12-04T05:00:00Z"), s.next(i("2026-12-04T04:59:59Z")));
    }

    @Test
    void atSkipsTheDaysNotListed() {
        Schedule s = at(List.of("06:00"), List.of("mon", "tue", "wed", "thu", "fri"), "Europe/Prague");
        assertEquals(i("2026-12-07T05:00:00Z"), s.next(i("2026-12-04T05:00:00Z")), "from Friday's slot to Monday's");
    }

    @Test
    void aTimeInTheSpringGapIsTheFirstInstantAfterItAndTimesThatMeetThereAreOneSlot() {
        // 2026-03-29 in Prague: 02:00 CET jumps to 03:00 CEST, at 01:00Z
        Schedule s = at(List.of("02:10", "02:40", "03:00"), null, "Europe/Prague");
        Instant gap = i("2026-03-29T01:00:00Z");
        assertEquals(gap, s.next(i("2026-03-28T23:00:00Z")));
        assertEquals(i("2026-03-30T00:10:00Z"), s.next(gap), "the three times are one slot: the next is the next day's 02:10 CEST");
        assertEquals(gap, s.consumed(i("2026-03-28T23:00:00Z"), i("2026-03-29T01:30:00Z")));
    }

    @Test
    void aTimeThatOccursTwiceInAutumnIsItsFirstInstant() {
        // 2026-10-25 in Prague: 03:00 CEST goes back to 02:00 CET, at 01:00Z; 02:30 is 00:30Z, then 01:30Z
        Schedule s = at(List.of("02:30"), null, "Europe/Prague");
        assertEquals(i("2026-10-25T00:30:00Z"), s.next(i("2026-10-24T12:00:00Z")));
        assertEquals(i("2026-10-26T01:30:00Z"), s.next(i("2026-10-25T00:30:00Z")), "the second 02:30 is no slot");
    }

    @Test
    void anOutageOfManyDaysIsConsumedUpToTheLastSlotBeforeTheStart() {
        Schedule s = at(List.of("06:00"), null, "UTC");
        assertEquals(i("2026-12-09T06:00:00Z"), s.consumed(i("2026-12-01T06:00:00Z"), i("2026-12-09T07:00:00Z")));
        assertEquals(i("2026-12-01T06:00:00Z"), s.consumed(i("2026-12-01T06:00:00Z"), i("2026-12-02T05:59:59Z")));
    }

    @Test
    void theNextSlotIsAlwaysAfterTheLastOneAndConsumedNeverPassesTheStart() {
        List<Schedule> schedules = List.of(every("7s"), at(List.of("00:00", "02:30", "23:59"), List.of("sun", "wed"), "Europe/Prague"),
                at(List.of("01:30"), null, "America/St_Johns"), at(List.of("00:15"), null, "Australia/Lord_Howe"));
        List<Instant> points = new ArrayList<>();
        for (Instant p = i("2026-03-01T00:00:00Z"); p.isBefore(i("2026-11-30T00:00:00Z")); p = p.plus(Duration.ofMinutes(197))) points.add(p);
        for (Schedule s : schedules) {
            for (Instant p : points) {
                Instant next = s.next(p);
                assertTrue(next.isAfter(p), s + ": next(" + p + ") = " + next);
                Instant consumed = s.consumed(p, p.plus(Duration.ofDays(3)));
                assertTrue(!consumed.isBefore(p) && !consumed.isAfter(p.plus(Duration.ofDays(3))), s + ": consumed " + consumed + " from " + p);
                assertTrue(s.next(consumed).isAfter(p.plus(Duration.ofDays(3))), s + ": every slot up to the start was consumed, from " + p);
            }
        }
    }

    // --- the block

    @Test
    void theBlockHasExactlyOneFormAndRefusesWhatTheOtherTakes() {
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse(Map.of("every", "1m", "at", List.of("06:00"), "zone", "UTC")));
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse(Map.of("every", "1m", "zone", "UTC")), "zone is refused with every");
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse(Map.of("every", "1m", "days", List.of("mon"))));
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse(Map.of("at", List.of("06:00"))), "zone is required with at");
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse(Map.of("every", "1m", "when", "now")));
    }

    @Test
    void atTakesOneTo48DistinctTimesAnIanaZoneAndKnownDays() {
        assertThrows(IllegalArgumentException.class, () -> at(List.of(), null, "UTC"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("06:00", "06:00"), null, "UTC"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("24:00"), null, "UTC"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("6:00"), null, "UTC"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("06:00"), null, "+01:00"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("06:00"), null, "Mars/Olympus"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("06:00"), List.of("monday"), "UTC"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("06:00"), List.of(), "UTC"));
        assertThrows(IllegalArgumentException.class, () -> at(List.of("06:00"), List.of("mon", "mon"), "UTC"));
        List<String> many = new ArrayList<>();
        for (int m = 0; m < 49; m++) many.add(String.format("%02d:%02d", m / 2, m % 2 * 30));
        at(many.subList(0, 48), null, "UTC");
        assertThrows(IllegalArgumentException.class, () -> at(many, null, "UTC"));
    }

    @Test
    void aDirectAtCopiesItsSetsKeepsThemUnmodifiableAndRefusesNoDays() {
        java.util.TreeSet<java.time.LocalTime> times = new java.util.TreeSet<>(List.of(java.time.LocalTime.of(6, 0)));
        java.util.EnumSet<java.time.DayOfWeek> days = java.util.EnumSet.of(java.time.DayOfWeek.MONDAY);
        Schedule.At s = new Schedule.At(times, days, java.time.ZoneId.of("UTC"));
        times.add(java.time.LocalTime.of(7, 0));
        days.add(java.time.DayOfWeek.TUESDAY);
        assertEquals(1, s.times().size(), "the caller's set changed later: the schedule's did not");
        assertEquals(1, s.days().size());
        assertThrows(UnsupportedOperationException.class, () -> s.times().add(java.time.LocalTime.of(8, 0)));
        assertThrows(UnsupportedOperationException.class, () -> s.days().add(java.time.DayOfWeek.FRIDAY));
        assertThrows(IllegalArgumentException.class,
                () -> new Schedule.At(times, java.util.EnumSet.noneOf(java.time.DayOfWeek.class), java.time.ZoneId.of("UTC")), "no day: no slot ever");
    }

    @Test
    void aDeployThatWritesTheScheduleRunsEveryAtOnceAndAtAtItsNextSlot() {
        Schedule e = every("30s");
        assertEquals(T.minusSeconds(30), e.anchor(T), "every: one period before the deploy, so the first slot is the deploy's time");
        assertEquals(T, e.next(e.anchor(T)));
        Schedule a = at(List.of("06:00", "18:30"), null, "UTC");
        assertEquals(T, a.anchor(T), "at: the deploy's time, so no listed time before it runs");
        assertEquals(i("2026-12-04T18:30:00Z"), a.next(a.anchor(T)));
        assertEquals(i("2026-12-04T18:30:00Z"), a.next(a.anchor(i("2026-12-04T06:00:00Z"))), "a deploy at a listed time does not run it");
    }

    @Test
    void theCanonicalTextIsTheSameForTheSameSlots() {
        assertEquals("{\"every\":\"1m\"}", every("60s").canonical());
        assertEquals(every("60000ms").canonical(), every("1m").canonical());
        assertEquals("{\"every\":\"1500ms\"}", every("1500ms").canonical());
        assertEquals("{\"at\":[\"06:00\",\"18:30\"],\"days\":[\"mon\",\"tue\",\"wed\",\"thu\",\"fri\",\"sat\",\"sun\"],\"zone\":\"Europe/Prague\"}",
                at(List.of("18:30", "06:00"), null, "Europe/Prague").canonical());
        assertEquals(at(List.of("06:00"), List.of("fri", "mon"), "UTC").canonical(), at(List.of("06:00"), List.of("mon", "fri"), "UTC").canonical());
        assertEquals(every("90s"), Schedule.parse(new JsonObject(every("90s").canonical()).getMap()), "the canonical text parses back");
        Schedule prague = at(List.of("18:30", "06:00"), List.of("sat"), "Europe/Prague");
        assertEquals(prague, Schedule.parse(new JsonObject(prague.canonical()).getMap()));
    }
}
