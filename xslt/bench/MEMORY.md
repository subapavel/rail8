# The engine's memory against Saxon

Written by `dev.rail8.xslt.bench.Memory` from 3 runs, one after another, each measuring every row on
both sides in turn. Each cell is the median of the runs, with the lowest and the highest. Time is the
median of one JMH fork's measured iterations; allocated is JMH's `gc.alloc.rate.norm` in that fork; peak is
the smallest heap, under the serial collector, in which a JVM holding only that side and that row runs it
5 times and for 3000 ms at least, found to within 256 KiB or 1 %. A row holds when the engine's median is at
most Saxon's in allocated bytes and in peak heap, and the engine is not slower than its earlier median in every run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4
- Saxon: 12.4

| Row | Engine time | Saxon time | Engine allocated | Saxon allocated | Allocated | Engine peak | Saxon peak | Peak | Engine time before | Time |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| invoice-2k | 29.77 us (29.55–30.45) | 61.10 us (59.22–61.68) | 0.08 MiB (0.08–0.08) | 0.13 MiB (0.13–0.13) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds | 40.63 us (40.14–43.19) | not slower |
| invoice-100k | 1266.10 us (1212.52–1291.83) | 2518.98 us (2435.33–2576.58) | 3.21 MiB (3.21–3.21) | 3.95 MiB (3.95–4.10) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds | 1683.36 us (1558.35–2275.98) | not slower |
| invoice-10m | 125620.65 us (123327.31–127937.27) | 236583.59 us (233401.97–240580.01) | 335.91 MiB (328.89–335.91) | 385.03 MiB (378.02–385.03) | holds | 50.50 MiB (50.50–50.50) | 50.50 MiB (50.50–50.50) | holds | 211837.26 us (193163.56–228579.73) | not slower |
| identity-100k | 977.85 us (977.36–992.68) | 2928.03 us (2919.11–2942.43) | 1.38 MiB (1.38–1.49) | 2.43 MiB (2.43–2.43) | holds | 4.25 MiB (4.25–4.25) | 4.25 MiB (4.25–4.25) | holds | 2097.67 us (2051.37–2501.88) | not slower |
| identity-10m | 97635.02 us (96365.77–97976.89) | 285860.73 us (285768.82–292637.60) | 150.59 MiB (150.59–150.59) | 233.58 MiB (233.58–235.92) | holds | 70.50 MiB (70.50–70.50) | 70.50 MiB (70.50–70.50) | holds | 203587.87 us (196756.93–209804.44) | not slower |
| five-conditions-2k | 13.64 us (13.58–14.16) | 57.07 us (56.43–58.30) | 0.04 MiB (0.04–0.04) | 0.16 MiB (0.16–0.16) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds | 14.65 us (14.06–14.77) | not slower |
| five-conditions-100k | 498.42 us (496.66–505.12) | 1752.89 us (1727.89–1762.35) | 1.22 MiB (1.22–1.22) | 1.39 MiB (1.39–1.39) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds | 524.91 us (495.72–579.81) | not slower |
| one-condition-2k | 11.03 us (10.64–11.05) | 45.69 us (45.60–47.48) | 0.03 MiB (0.03–0.03) | 0.09 MiB (0.09–0.09) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds | 11.73 us (11.19–12.08) | not slower |
| one-condition-100k | 392.88 us (379.29–400.31) | 1621.07 us (1613.86–1634.06) | 0.90 MiB (0.90–0.90) | 1.08 MiB (1.08–1.08) | holds | 6.25 MiB (6.25–6.25) | 6.25 MiB (6.25–6.25) | holds | 415.17 us (396.65–420.16) | not slower |
| compile | 14.35 us (13.96–14.61) | 133.16 us (129.12–141.61) | 0.04 MiB (0.04–0.04) | 0.20 MiB (0.20–0.20) | holds | 4.25 MiB (4.25–4.25) | 6.25 MiB (6.25–6.25) | holds | 15.06 us (14.55–15.53) | not slower |
