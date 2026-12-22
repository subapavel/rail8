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
| invoice-2k | 29.77 us (29.69–30.92) | 62.92 us (60.70–64.03) | 0.08 MiB (0.08–0.08) | 0.13 MiB (0.13–0.13) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-100k | 1305.05 us (1261.85–1314.51) | 2621.44 us (2576.30–2838.29) | 3.11 MiB (3.11–3.11) | 3.86 MiB (3.86–4.00) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-10m | 130121.76 us (121272.79–133799.02) | 235838.35 us (231388.22–248934.29) | 326.37 MiB (319.36–333.38) | 382.51 MiB (375.50–386.01) | holds | 40.25 MiB (40.25–40.25) | 42.25 MiB (42.25–42.25) | holds |
| identity-100k | 961.59 us (959.46–970.77) | 2907.89 us (2904.75–2911.17) | 1.21 MiB (1.21–1.21) | 2.15 MiB (2.15–2.15) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| identity-10m | 94316.95 us (92064.50–94571.70) | 283235.43 us (279210.95–285810.80) | 121.98 MiB (121.98–121.98) | 207.31 MiB (204.97–207.31) | holds | 40.25 MiB (40.25–40.25) | 42.25 MiB (42.25–42.25) | holds |
| five-conditions-2k | 14.24 us (13.83–14.26) | 62.67 us (57.37–63.47) | 0.04 MiB (0.04–0.04) | 0.16 MiB (0.16–0.16) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| five-conditions-100k | 509.99 us (486.95–524.11) | 1773.23 us (1718.72–1831.73) | 1.22 MiB (1.22–1.22) | 1.39 MiB (1.39–1.39) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-2k | 10.84 us (10.41–10.95) | 47.37 us (45.64–47.82) | 0.03 MiB (0.03–0.03) | 0.09 MiB (0.09–0.09) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-100k | 394.60 us (390.71–428.39) | 1703.38 us (1595.69–1718.74) | 0.90 MiB (0.90–0.90) | 1.08 MiB (1.08–1.08) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| compile | 15.34 us (15.31–15.47) | 150.47 us (136.03–160.36) | 0.04 MiB (0.04–0.04) | 0.20 MiB (0.20–0.20) | holds | 4.25 MiB (4.25–4.25) | 6.25 MiB (6.25–6.25) | holds |
| deep-identity-10m | 97407.75 us (97338.09–98007.16) | 284661.94 us (282405.42–286052.80) | 133.77 MiB (133.77–133.77) | 204.99 MiB (196.81–207.33) | holds | 50.50 MiB (50.50–50.50) | 42.25 MiB (42.25–42.25) | **fails** |
| deep-records-10m | 13669.15 us (13497.99–13929.84) | 11396.70 us (11178.32–11440.59) | 31.52 MiB (31.40–31.52) | 8.71 MiB (8.71–9.01) | **fails** | 16.25 MiB (16.25–16.25) | 4.25 MiB (4.25–4.25) | **fails** |

## The deep rows on `main`

Added by hand, not written by `Memory`: the engine of `main` at c4d0145, run with this bench's `MemoryBench` in its own
3 runs, each cell the median of them. Saxon's numbers are those of the table above.

| Row | Engine time on `main` | Engine allocated on `main` | Engine peak on `main` | Saxon allocated | Saxon peak |
| --- | --- | --- | --- | --- | --- |
| deep-identity-10m | 206043.81 us (192472.90–212460.91) | 588.42 MiB (588.42–588.42) | 74.50 MiB (74.50–74.50) | 204.99 MiB | 42.25 MiB |
| deep-records-10m | 19866.24 us (18442.91–20376.95) | 74.10 MiB (73.92–74.22) | 42.25 MiB (42.25–42.25) | 8.71 MiB | 4.25 MiB |
