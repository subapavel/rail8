package dev.rail8.xslt.bench;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The engine's peak heap against Saxon-HE's on rows of {@link MemoryBench}, each side in a JVM of its own that loads its
 * classes from {@code benchmarks.jar}, the jar the measurements are made with: a class path of many jars keeps the central
 * directory of each jar it opens, which hides a difference of a few MiB.
 */
class MemoryIT {

    @Test
    void the_engine_runs_the_2_kB_and_100_kB_rows_in_the_smallest_heap_that_holds_saxon() {
        for (String row : List.of("invoice-2k", "invoice-100k", "identity-100k", "one-condition-2k", "one-condition-100k",
                "five-conditions-100k")) {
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
}
