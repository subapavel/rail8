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
| invoice-2k | 28.05 us (27.99–29.57) | 59.32 us (57.43–59.95) | 0.08 MiB (0.08–0.08) | 0.13 MiB (0.13–0.13) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-100k | 1182.93 us (1150.70–1203.21) | 2434.03 us (2426.58–2440.50) | 3.11 MiB (3.11–3.11) | 3.86 MiB (3.86–3.86) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| invoice-10m | 119518.06 us (119454.88–121549.19) | 231187.50 us (228704.66–232019.40) | 326.37 MiB (326.37–326.37) | 375.50 MiB (371.99–375.50) | holds | 40.25 MiB (40.25–40.25) | 42.25 MiB (42.25–42.25) | holds |
| identity-100k | 913.95 us (908.08–924.82) | 2877.88 us (2844.63–2963.63) | 1.10 MiB (1.10–1.21) | 2.15 MiB (2.15–2.15) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds |
| identity-10m | 92640.89 us (88467.69–93014.08) | 272318.82 us (271031.94–285289.81) | 121.98 MiB (121.98–121.98) | 207.31 MiB (204.97–207.31) | holds | 40.25 MiB (40.25–40.25) | 42.25 MiB (42.25–42.25) | holds |
| five-conditions-2k | 13.94 us (13.62–13.97) | 56.61 us (54.20–57.24) | 0.04 MiB (0.04–0.04) | 0.16 MiB (0.16–0.16) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| five-conditions-100k | 480.75 us (478.39–486.21) | 1714.84 us (1710.97–1717.48) | 1.22 MiB (1.22–1.22) | 1.39 MiB (1.39–1.39) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-2k | 10.68 us (10.19–10.89) | 44.15 us (43.50–44.52) | 0.03 MiB (0.03–0.03) | 0.09 MiB (0.09–0.09) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| one-condition-100k | 381.34 us (371.80–389.15) | 1595.40 us (1485.72–1621.56) | 0.90 MiB (0.90–0.90) | 1.08 MiB (1.08–1.08) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds |
| compile | 13.62 us (13.54–14.87) | 134.04 us (127.47–134.51) | 0.04 MiB (0.04–0.04) | 0.20 MiB (0.20–0.20) | holds | 4.25 MiB (4.25–4.25) | 6.25 MiB (6.25–6.25) | holds |
