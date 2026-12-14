# The regex package against Saxon

Written by `dev.rail8.xslt.regex.RegexBench` from one run, one thread, JMH average time per operation
(R17: the slowest single call of all its single shots). Ratio is the reference's time over the engine's.
A row slower than the reference fails the run; a row that beats the reference but misses its target is a miss.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Params | Engine | Bytes per op | Saxon 12.4 | Ratio | Target | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R1 | whole match, 22 characters, prepared |  | 57.8 ns ± 5.6 ns | 0.000 | 466.1 ns | 8.1 | 5.0 ×; 0 B | met |
| R2 | whole match, 10 characters, prepared |  | 43.2 ns ± 1.6 ns | 0.000 | 471.8 ns | 10.9 | 5.0 ×; 0 B | met |
| R3 | matches ERROR\|WARN\|FATAL, 120-character lines |  | 270.4 ns ± 59.5 ns | 0.002 | 14.87 µs | 55.0 | 10.0 ×; 0 B | met |
| R4 | matches the e-mail pattern, 80-character lines |  | 161.2 ns ± 6.6 ns | 0.001 | 6.02 µs | 37.4 | 5.0 ×; 0 B | met |
| R5 | every match and both groups, 40-character rows |  | 472.5 ns ± 60.8 ns | 112.003 | 3.80 µs | 8.0 | 8.0 × | met |
| R6 | every match of ,\s* in 1 MB |  | 9.63 ms ± 1.09 ms | 163.053 | 44.29 ms | 4.6 | 3.0 × | met |
| R7 | matches without a match in 1 MB |  | 22.38 µs ± 3.45 µs | 0.157 | 5.61 ms | 250.7 | 20.0 × | met |
| R8 | every match of the e-mail pattern in 80 KB |  | 248.76 µs ± 45.33 µs | 97.739 | 29.54 ms | 118.8 | 8.0 × | met |
| R8 | the same with three groups |  | 379.15 µs ± 76.62 µs | 122.648 | 30.16 ms | 79.6 | 6.0 × | met |
| R9 | R1 on subjects not ASCII |  | 61.9 ns ± 9.1 ns | 0.000 | 646.8 ns | 10.5 | 2.0 × | met |
| R9 | R4 on subjects not ASCII |  | 221.3 ns ± 21.8 ns | 0.002 | 6.24 µs | 28.2 | 2.0 × | met |
| R9 | R5 on subjects not ASCII |  | 628.1 ns ± 73.5 ns | 112.004 | 3.99 µs | 6.4 | 2.0 × | met |
| R10 | Regexes.computed, cold | R1 | 767.7 ns ± 67.0 ns | 2976.005 | 2.79 µs | 3.6 | 1.0 × | met |
| R10 | Regexes.computed, cold | R15 | 570.4 ns ± 61.5 ns | 2456.004 | 1.10 µs | 1.9 | 1.0 × | met |
| R10 | Regexes.computed, cold | R2 | 620.4 ns ± 104.1 ns | 2496.004 | 1.88 µs | 3.0 | 1.0 × | met |
| R10 | Regexes.computed, cold | R3 | 1.01 µs ± 76.9 ns | 4080.007 | 2.07 µs | 2.0 | 1.0 × | met |
| R10 | Regexes.computed, cold | R4 | 905.4 ns ± 118.9 ns | 3368.006 | 3.83 µs | 4.2 | 1.0 × | met |
| R10 | Regexes.computed, cold | R5 | 752.3 ns ± 66.8 ns | 3152.005 | 2.15 µs | 2.9 | 1.0 × | met |
| R10 | Regexes.computed, cold | R6 | 414.8 ns ± 45.7 ns | 2312.003 | 692.0 ns | 1.7 | 1.0 × | met |
| R10 | Regexes.computed, cold | R7 | 634.6 ns ± 74.4 ns | 2752.004 | 2.26 µs | 3.6 | 1.0 × | met |
| R10 | Regexes.computed, cold | R8 | 1.11 µs ± 62.0 ns | 4024.008 | 4.35 µs | 3.9 | 1.0 × | met |
| R11 | R1 on the VM alone |  | 93.4 ns ± 11.2 ns | 0.001 | 466.1 ns | 5.0 | 2.0 × | met |
| R11 | R4 on the VM alone |  | 1.76 µs ± 430.9 ns | 0.012 | 6.02 µs | 3.4 | 2.0 × | met |
| R11 | R5 on the VM alone |  | 415.5 ns ± 121.9 ns | 112.003 | 3.80 µs | 9.1 | 2.0 × | met |
| R12 | test 4 at 1 MB, prepared | ((a*)*)*c | 45.38 µs ± 5.92 µs | 112.318 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, prepared | ([A-Z]+)-([0-9]+) | 46.13 µs ± 7.85 µs | 112.323 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ((a*)*)*c | 52.75 µs ± 24.85 µs | 11112.370 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ([A-Z]+)-([0-9]+) | 57.19 µs ± 13.73 µs | 13104.401 |  |  | under 100.00 ms | met |
| R13 | Regexes.literal, automata included | R1 | 7.47 µs ± 1.29 µs | 15544.053 | 2.79 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R15 | 552.3 ns ± 95.2 ns | 2320.004 | 1.10 µs | 2.0 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R2 | 9.17 µs ± 691.3 ns | 21304.064 | 1.88 µs | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R3 | 16.52 µs ± 3.77 µs | 29640.116 | 2.07 µs | 0.1 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R4 | 9.18 µs ± 1.14 µs | 18256.065 | 3.83 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R5 | 4.28 µs ± 1.07 µs | 12536.030 | 2.15 µs | 0.5 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R6 | 3.03 µs ± 284.2 ns | 9920.021 | 692.0 ns | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R7 | 5.85 µs ± 400.5 ns | 14928.041 | 2.26 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R8 | 9.30 µs ± 1.29 µs | 18912.065 | 4.35 µs | 0.5 | under 200.00 µs | met |
| R14 | R1 under the flag i |  | 59.9 ns ± 8.0 ns | 0.000 | 1.13 µs | 18.9 | 3.0 × | met |
| R14 | R4 under the flag i |  | 193.7 ns ± 28.1 ns | 0.001 | 3.07 µs | 15.9 | 3.0 × | met |
| R15 | matches (\w+) \1, 80-character lines |  | 1.43 µs ± 81.1 ns | 0.010 | 24.86 µs | 17.4 | 2.0 × | met |
| R17 | slowest of the first 10 000 calls of R4, computed from cold |  | 1.30 ms ± 0.0 ns | 266300.000 |  |  | under 1.00 ms | miss |
