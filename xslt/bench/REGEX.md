# The regex package against Saxon

Written by `dev.rail8.xslt.regex.RegexBench` from one run, one thread, JMH average time per operation
(R17: the slowest single call of all its single shots). Ratio is the reference's time over the engine's.
A row slower than the reference fails the run; a row that beats the reference but misses its target is a miss.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Params | Engine | Bytes per op | Saxon 12.4 | Ratio | Target | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R1 | whole match, 22 characters, prepared |  | 79.7 ns ± 3.4 ns | 0.001 | 475.2 ns | 6.0 | 5.0 ×; 0 B | met |
| R2 | whole match, 10 characters, prepared |  | 40.1 ns ± 4.8 ns | 0.000 | 468.1 ns | 11.7 | 5.0 ×; 0 B | met |
| R3 | matches ERROR\|WARN\|FATAL, 120-character lines |  | 266.7 ns ± 41.9 ns | 0.002 | 15.02 µs | 56.3 | 10.0 ×; 0 B | met |
| R4 | matches the e-mail pattern, 80-character lines |  | 189.9 ns ± 25.2 ns | 0.001 | 6.08 µs | 32.0 | 5.0 ×; 0 B | met |
| R5 | every match and both groups, 40-character rows |  | 627.4 ns ± 109.3 ns | 104.004 | 3.95 µs | 6.3 | 8.0 × | miss |
| R6 | every match of ,\s* in 1 MB |  | 11.16 ms ± 1.37 ms | 165.386 | 41.14 ms | 3.7 | 3.0 × | met |
| R7 | matches without a match in 1 MB |  | 2.31 ms ± 239.93 µs | 16.116 | 6.78 ms | 2.9 | 20.0 × | miss |
| R8 | every match of the e-mail pattern in 80 KB |  | 291.12 µs ± 57.60 µs | 90.037 | 30.07 ms | 103.3 | 8.0 × | met |
| R8 | the same with three groups |  | 399.72 µs ± 53.35 µs | 114.794 | 29.57 ms | 74.0 | 6.0 × | met |
| R9 | R1 on subjects not ASCII |  | 80.1 ns ± 5.6 ns | 0.001 | 350.0 ns | 4.4 | 2.0 × | met |
| R9 | R4 on subjects not ASCII |  | 309.4 ns ± 23.5 ns | 0.002 | 6.24 µs | 20.2 | 2.0 × | met |
| R9 | R5 on subjects not ASCII |  | 675.0 ns ± 122.5 ns | 104.005 | 3.95 µs | 5.8 | 2.0 × | met |
| R10 | Regexes.computed, cold | R1 | 796.6 ns ± 28.5 ns | 2944.006 | 2.96 µs | 3.7 | 1.0 × | met |
| R10 | Regexes.computed, cold | R15 | 601.7 ns ± 72.5 ns | 2448.004 | 1.09 µs | 1.8 | 1.0 × | met |
| R10 | Regexes.computed, cold | R2 | 609.9 ns ± 109.7 ns | 2488.004 | 1.99 µs | 3.3 | 1.0 × | met |
| R10 | Regexes.computed, cold | R3 | 1.06 µs ± 200.1 ns | 4072.007 | 2.19 µs | 2.1 | 1.0 × | met |
| R10 | Regexes.computed, cold | R4 | 950.2 ns ± 54.2 ns | 3360.007 | 3.73 µs | 3.9 | 1.0 × | met |
| R10 | Regexes.computed, cold | R5 | 750.4 ns ± 123.5 ns | 3144.005 | 2.29 µs | 3.1 | 1.0 × | met |
| R10 | Regexes.computed, cold | R6 | 424.1 ns ± 45.1 ns | 2304.003 | 717.3 ns | 1.7 | 1.0 × | met |
| R10 | Regexes.computed, cold | R7 | 625.2 ns ± 75.0 ns | 2744.004 | 2.35 µs | 3.8 | 1.0 × | met |
| R10 | Regexes.computed, cold | R8 | 1.16 µs ± 110.8 ns | 4016.008 | 4.41 µs | 3.8 | 1.0 × | met |
| R11 | R1 on the VM alone |  | 98.3 ns ± 13.6 ns | 0.001 | 475.2 ns | 4.8 | 2.0 × | met |
| R11 | R4 on the VM alone |  | 1.75 µs ± 255.8 ns | 0.012 | 6.08 µs | 3.5 | 2.0 × | met |
| R11 | R5 on the VM alone |  | 439.0 ns ± 49.5 ns | 104.003 | 3.95 µs | 9.0 | 2.0 × | met |
| R12 | test 4 at 1 MB, prepared | ((a*)*)*c | 3.82 ms ± 231.54 µs | 130.612 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, prepared | ([A-Z]+)-([0-9]+) | 3.75 ms ± 404.86 µs | 130.123 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ((a*)*)*c | 3.84 ms ± 487.38 µs | 11156.891 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ([A-Z]+)-([0-9]+) | 3.83 ms ± 362.11 µs | 13415.541 |  |  | under 100.00 ms | met |
| R13 | Regexes.literal, automata included | R1 | 7.74 µs ± 536.3 ns | 15512.054 | 2.96 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R15 | 570.4 ns ± 72.3 ns | 2344.004 | 1.09 µs | 1.9 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R2 | 9.80 µs ± 894.3 ns | 21296.069 | 1.99 µs | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R3 | 18.17 µs ± 1.90 µs | 29632.128 | 2.19 µs | 0.1 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R4 | 9.57 µs ± 1.54 µs | 18248.067 | 3.73 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R5 | 4.35 µs ± 499.1 ns | 12528.031 | 2.29 µs | 0.5 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R6 | 3.24 µs ± 158.2 ns | 9912.023 | 717.3 ns | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R7 | 6.41 µs ± 1.32 µs | 14984.045 | 2.35 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R8 | 10.04 µs ± 1.09 µs | 18904.071 | 4.41 µs | 0.4 | under 200.00 µs | met |
| R14 | R1 under the flag i |  | 68.8 ns ± 21.9 ns | 0.000 | 1.29 µs | 18.7 | 3.0 × | met |
| R14 | R4 under the flag i |  | 194.5 ns ± 25.2 ns | 0.001 | 9.51 µs | 48.9 | 3.0 × | met |
| R15 | matches (\w+) \1, 80-character lines |  | 1.49 µs ± 161.9 ns | 0.010 | 26.53 µs | 17.8 | 2.0 × | met |
| R17 | slowest of the first 10 000 calls of R4, computed from cold |  | 20.98 ms ± 0.0 ns | 266295.600 |  |  | under 1.00 ms | miss |
