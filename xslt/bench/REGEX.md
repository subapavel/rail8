# The regex package against Saxon

Written by `dev.rail8.xslt.regex.RegexBench` from one run, one thread, JMH average time per operation
(R17: the slowest single call of all its single shots). Ratio is the reference's time over the engine's.
A row slower than the reference fails the run; a row that beats the reference but misses its target is a miss.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Params | Engine | Bytes per op | Saxon 12.4 | Ratio | Target | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R1 | whole match, 22 characters, prepared |  | 64.5 ns ± 20.4 ns | 0.000 | 330.9 ns | 5.1 | 5.0 ×; 0 B | met |
| R2 | whole match, 10 characters, prepared |  | 33.2 ns ± 9.5 ns | 0.000 | 472.2 ns | 14.2 | 5.0 ×; 0 B | met |
| R3 | matches ERROR\|WARN\|FATAL, 120-character lines |  | 269.3 ns ± 56.8 ns | 0.002 | 15.19 µs | 56.4 | 10.0 ×; 0 B | met |
| R4 | matches the e-mail pattern, 80-character lines |  | 187.9 ns ± 61.8 ns | 0.001 | 5.86 µs | 31.2 | 5.0 ×; 0 B | met |
| R5 | every match and both groups, 40-character rows |  | 649.4 ns ± 89.0 ns | 112.005 | 3.89 µs | 6.0 | 8.0 × | miss |
| R6 | every match of ,\s* in 1 MB |  | 9.49 ms ± 2.95 ms | 161.870 | 41.02 ms | 4.3 | 3.0 × | met |
| R7 | matches without a match in 1 MB |  | 22.27 µs ± 2.95 µs | 0.156 | 7.92 ms | 355.5 | 20.0 × | met |
| R8 | every match of the e-mail pattern in 80 KB |  | 262.30 µs ± 43.91 µs | 97.830 | 33.45 ms | 127.5 | 8.0 × | met |
| R8 | the same with three groups |  | 426.27 µs ± 84.36 µs | 122.976 | 11.20 ms | 26.3 | 6.0 × | met |
| R9 | R1 on subjects not ASCII |  | 79.0 ns ± 42.6 ns | 0.001 | 770.0 ns | 9.7 | 2.0 × | met |
| R9 | R4 on subjects not ASCII |  | 272.5 ns ± 187.3 ns | 0.002 | 6.77 µs | 24.8 | 2.0 × | met |
| R9 | R5 on subjects not ASCII |  | 745.5 ns ± 293.0 ns | 112.005 | 4.43 µs | 5.9 | 2.0 × | met |
| R10 | Regexes.computed, cold | R1 | 827.6 ns ± 183.2 ns | 2976.006 | 3.33 µs | 4.0 | 1.0 × | met |
| R10 | Regexes.computed, cold | R15 | 569.8 ns ± 81.6 ns | 2456.004 | 1.14 µs | 2.0 | 1.0 × | met |
| R10 | Regexes.computed, cold | R2 | 647.2 ns ± 115.7 ns | 2496.005 | 2.07 µs | 3.2 | 1.0 × | met |
| R10 | Regexes.computed, cold | R3 | 1.05 µs ± 133.2 ns | 4080.007 | 2.18 µs | 2.1 | 1.0 × | met |
| R10 | Regexes.computed, cold | R4 | 904.6 ns ± 121.7 ns | 3368.006 | 3.93 µs | 4.3 | 1.0 × | met |
| R10 | Regexes.computed, cold | R5 | 921.8 ns ± 328.7 ns | 3152.006 | 2.14 µs | 2.3 | 1.0 × | met |
| R10 | Regexes.computed, cold | R6 | 480.1 ns ± 201.9 ns | 2344.003 | 752.9 ns | 1.6 | 1.0 × | met |
| R10 | Regexes.computed, cold | R7 | 745.3 ns ± 370.9 ns | 2752.005 | 2.62 µs | 3.5 | 1.0 × | met |
| R10 | Regexes.computed, cold | R8 | 1.24 µs ± 532.9 ns | 4024.009 | 4.76 µs | 3.8 | 1.0 × | met |
| R11 | R1 on the VM alone |  | 72.4 ns ± 29.1 ns | 0.001 | 330.9 ns | 4.6 | 2.0 × | met |
| R11 | R4 on the VM alone |  | 1.83 µs ± 234.4 ns | 0.013 | 5.86 µs | 3.2 | 2.0 × | met |
| R11 | R5 on the VM alone |  | 505.5 ns ± 260.3 ns | 112.004 | 3.89 µs | 7.7 | 2.0 × | met |
| R12 | test 4 at 1 MB, prepared | ((a*)*)*c | 51.95 µs ± 17.98 µs | 112.364 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, prepared | ([A-Z]+)-([0-9]+) | 48.39 µs ± 29.36 µs | 112.340 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ((a*)*)*c | 63.20 µs ± 34.21 µs | 11216.443 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ([A-Z]+)-([0-9]+) | 70.18 µs ± 38.47 µs | 13104.493 |  |  | under 100.00 ms | met |
| R13 | Regexes.literal, automata included | R1 | 8.28 µs ± 1.74 µs | 15544.058 | 3.33 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R15 | 557.0 ns ± 200.4 ns | 2320.004 | 1.14 µs | 2.0 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R2 | 11.67 µs ± 4.27 µs | 21304.082 | 2.07 µs | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R3 | 30.82 µs ± 25.60 µs | 29640.217 | 2.18 µs | 0.1 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R4 | 11.04 µs ± 4.55 µs | 18256.078 | 3.93 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R5 | 4.52 µs ± 837.9 ns | 12536.032 | 2.14 µs | 0.5 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R6 | 3.59 µs ± 1.17 µs | 9920.025 | 752.9 ns | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R7 | 6.96 µs ± 3.05 µs | 14928.049 | 2.62 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R8 | 10.75 µs ± 3.03 µs | 18912.076 | 4.76 µs | 0.4 | under 200.00 µs | met |
| R14 | R1 under the flag i |  | 87.1 ns ± 19.9 ns | 0.001 | 1.18 µs | 13.6 | 3.0 × | met |
| R14 | R4 under the flag i |  | 155.5 ns ± 22.0 ns | 0.001 | 9.67 µs | 62.2 | 3.0 × | met |
| R15 | matches (\w+) \1, 80-character lines |  | 1.50 µs ± 215.4 ns | 0.010 | 26.67 µs | 17.8 | 2.0 × | met |
| R17 | slowest of the first 10 000 calls of R4, computed from cold |  | 697.74 µs ± 0.0 ns | 266291.200 |  |  | under 1.00 ms | met |
