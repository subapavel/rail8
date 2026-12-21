# The engine's memory against Saxon

Written by `dev.rail8.xslt.bench.Memory` from 3 runs, one after another, each measuring every row on
both sides in turn. Each cell is the median of the runs, with the lowest and the highest. Time is the
median of one JMH fork's measured iterations; allocated is JMH's `gc.alloc.rate.norm` in that fork; peak is
the smallest heap, under the serial collector, in which a JVM holding only that side and that row runs it
5 times and for 3000 ms at least, found to within 256 KiB or 1 %. A row holds when the engine's median is at
most Saxon's in allocated bytes and in peak heap.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4
- Saxon: 12.4

| Row | Engine time | Saxon time | Engine allocated | Saxon allocated | Allocated | Engine peak | Saxon peak | Peak |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| invoice-2k | 30.31 us (30.22–30.38) | 63.71 us (61.44–64.17) | 0.08 MiB (0.08–0.08) | 0.13 MiB (0.13–0.13) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-100k | 1279.00 us (1232.44–1295.86) | 2509.68 us (2461.91–2511.23) | 3.11 MiB (3.11–3.11) | 3.86 MiB (3.86–3.86) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-10m | 126465.86 us (121650.85–127622.53) | 236995.71 us (234155.95–240655.93) | 319.36 MiB (319.36–326.37) | 371.99 MiB (371.99–371.99) | holds | 40.25 MiB (40.25–40.25) | 42.25 MiB (42.25–42.25) | holds |
| identity-100k | 949.91 us (946.95–961.13) | 3016.60 us (2927.87–3021.23) | 1.10 MiB (1.10–1.21) | 2.15 MiB (2.15–2.15) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| identity-10m | 95576.92 us (93279.19–97723.99) | 274851.14 us (273045.60–288665.01) | 121.98 MiB (121.98–121.98) | 207.31 MiB (204.97–210.81) | holds | 40.25 MiB (40.25–40.25) | 42.25 MiB (42.25–42.25) | holds |
| five-conditions-2k | 13.90 us (13.61–13.93) | 59.29 us (57.24–60.97) | 0.04 MiB (0.04–0.04) | 0.16 MiB (0.16–0.16) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| five-conditions-100k | 511.26 us (496.20–529.20) | 1814.86 us (1755.35–1819.12) | 1.22 MiB (1.22–1.22) | 1.39 MiB (1.39–1.39) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-2k | 11.44 us (10.83–11.52) | 45.88 us (44.62–46.47) | 0.03 MiB (0.03–0.03) | 0.09 MiB (0.09–0.09) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-100k | 396.92 us (392.03–401.91) | 1679.92 us (1569.88–1705.24) | 0.90 MiB (0.90–0.90) | 1.08 MiB (1.08–1.08) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| compile | 14.92 us (14.46–15.04) | 142.18 us (139.30–143.38) | 0.04 MiB (0.04–0.04) | 0.20 MiB (0.20–0.20) | holds | 4.25 MiB (4.25–4.25) | 6.25 MiB (6.25–6.25) | holds |
