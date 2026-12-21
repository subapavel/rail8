package dev.rail8.xslt.bench;

import dev.rail8.xslt.bench.Memory.Measured;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The engine's memory against Saxon-HE's on rows of {@link MemoryBench}, each side in a JVM or a measurement of its own, and
 * the arithmetic of {@link Memory}.
 */
class MemoryTest {

    @Test
    void the_engine_runs_the_2_kB_and_100_kB_rows_in_the_smallest_heap_that_holds_saxon() {
        for (String row : List.of("invoice-2k", "one-condition-2k", "identity-100k")) {
            long saxon = Memory.smallestHeap(kib -> Memory.passes(row, "saxon", kib));
            assertThat(Memory.passes(row, "engine", saxon)).as(row + " on the engine in " + saxon + " KiB").isTrue();
        }
    }

    @Test
    void the_engine_runs_the_10_MB_rows_in_the_smallest_heap_that_holds_saxon() {
        for (String row : List.of("invoice-10m", "identity-10m")) {
            long saxon = Memory.smallestHeap(kib -> Memory.passes(row, "saxon", kib));
            assertThat(Memory.passes(row, "engine", saxon)).as(row + " on the engine in " + saxon + " KiB").isTrue();
        }
    }

    @Test
    void a_transformation_writes_its_output_to_a_sink_that_counts_its_bytes_and_keeps_none() throws Exception {
        for (String side : MemoryBench.SIDES) {
            Object written = MemoryBench.op("identity-100k", side).call();
            assertThat(written).as(side).isInstanceOf(Long.class);
            assertThat((Long) written).as(side + ": the bytes of the identity of a 100 kB invoice").isGreaterThan(100_000L);
        }
    }

    @Test
    void the_engine_allocates_at_most_what_saxon_does_on_the_100_kB_rows() throws Exception {
        for (String row : List.of("invoice-100k", "identity-100k")) {
            long engine = allocated(MemoryBench.op(row, "engine"));
            long saxon = allocated(MemoryBench.op(row, "saxon"));
            assertThat(engine).as(row + ": the engine's bytes against Saxon's " + saxon).isLessThanOrEqualTo(saxon);
        }
    }

    /** The fewest bytes one of ten operations allocates, after two hundred to warm it. */
    private static long allocated(Callable<Object> op) throws Exception {
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int i = 0; i < 200; i++) op.call();
        long least = Long.MAX_VALUE;
        for (int i = 0; i < 10; i++) {
            long before = threads.getCurrentThreadAllocatedBytes();
            op.call();
            least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
        }
        return least;
    }

    @Test
    void the_search_finds_the_smallest_heap_that_passes_to_within_its_step() {
        List<Long> tried = new ArrayList<>();
        long found = Memory.smallestHeap(kib -> {
            tried.add(kib);
            return kib >= 10_000;
        });
        assertThat(found).isGreaterThanOrEqualTo(10_000).isLessThanOrEqualTo(10_000 + Memory.STEP_KIB);
        assertThat(tried.getFirst()).isEqualTo(Memory.FIRST_KIB);
        assertThat(tried).allMatch(k -> k % Memory.STEP_KIB == 0);
    }

    @Test
    void the_search_doubles_past_the_first_heap_and_stops_within_one_percent() {
        long found = Memory.smallestHeap(kib -> kib >= 300_000);
        assertThat(found).isGreaterThanOrEqualTo(300_000).isLessThanOrEqualTo(303_000 + Memory.STEP_KIB);
        assertThatThrownBy(() -> Memory.smallestHeap(kib -> false)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void a_row_is_slower_only_when_every_run_is_above_the_median_before() {
        List<Measured> before = List.of(m(1, 100), m(2, 120), m(3, 90));
        assertThat(Memory.slower(List.of(m(1, 101), m(2, 130), m(3, 140)), before, "r")).isTrue();
        assertThat(Memory.slower(List.of(m(1, 101), m(2, 100), m(3, 140)), before, "r")).isFalse();
        assertThat(Memory.slower(List.of(m(1, 101)), List.of(), "r")).isFalse();
    }

    @Test
    void a_row_holds_when_the_engine_s_medians_are_at_most_saxon_s() {
        List<Measured> now = List.of(new Measured(1, "r", "engine", 1, 100, 1000), new Measured(1, "r", "saxon", 2, 100, 1000));
        assertThat(Memory.line(now, List.of(), "r").getValue()).isTrue();
        now = List.of(new Measured(1, "r", "engine", 1, 101, 1000), new Measured(1, "r", "saxon", 2, 100, 1000));
        assertThat(Memory.line(now, List.of(), "r").getValue()).isFalse();
        now = List.of(new Measured(1, "r", "engine", 1, 100, 1001), new Measured(1, "r", "saxon", 2, 100, 1000));
        assertThat(Memory.line(now, List.of(), "r").getValue()).isFalse();
    }

    @Test
    void a_measurement_reads_back_from_its_line() {
        Measured m = new Measured(2, "identity-10m", "saxon", 1234.5, 987654321, 73924608);
        assertThat(Measured.parse(m.tsv())).isEqualTo(m);
    }

    private static Measured m(int run, double micros) {
        return new Measured(run, "r", "engine", micros, 0, 0);
    }
}
