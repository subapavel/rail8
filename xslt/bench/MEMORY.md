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
| invoice-2k | 28.82 us (28.32–29.14) | 59.13 us (57.70–60.28) | 0.08 MiB (0.08–0.08) | 0.13 MiB (0.13–0.13) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-100k | 1218.10 us (1211.40–1227.59) | 2514.38 us (2480.72–2518.26) | 3.11 MiB (3.11–3.11) | 3.86 MiB (3.86–4.00) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-10m | 123654.30 us (119933.64–126618.83) | 232968.80 us (228139.74–235323.43) | 326.37 MiB (326.37–326.37) | 375.50 MiB (371.99–382.51) | holds | 40.25 MiB (40.25–40.25) | 42.25 MiB (42.25–42.25) | holds |
| identity-100k | 906.98 us (889.21–936.47) | 2888.43 us (2822.24–2907.23) | 1.10 MiB (1.10–1.21) | 2.15 MiB (2.15–2.15) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| identity-10m | 90164.57 us (89663.19–91628.85) | 269787.20 us (268164.26–283885.05) | 121.98 MiB (121.98–121.98) | 207.31 MiB (204.97–207.31) | holds | 38.25 MiB (38.25–38.25) | 42.25 MiB (42.25–42.25) | holds |
| five-conditions-2k | 13.42 us (13.30–13.86) | 55.86 us (55.38–57.50) | 0.04 MiB (0.04–0.04) | 0.16 MiB (0.16–0.16) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| five-conditions-100k | 482.74 us (480.09–489.63) | 1711.41 us (1673.60–1724.59) | 1.22 MiB (1.22–1.22) | 1.39 MiB (1.39–1.39) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-2k | 10.81 us (10.49–10.91) | 44.72 us (44.60–45.24) | 0.03 MiB (0.03–0.03) | 0.09 MiB (0.09–0.09) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-100k | 400.41 us (395.43–402.58) | 1555.06 us (1515.78–1569.09) | 0.90 MiB (0.90–0.90) | 1.08 MiB (1.08–1.08) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| compile | 14.07 us (13.59–14.20) | 136.29 us (132.36–143.39) | 0.04 MiB (0.04–0.04) | 0.20 MiB (0.20–0.20) | holds | 4.25 MiB (4.25–4.25) | 6.25 MiB (6.25–6.25) | holds |
