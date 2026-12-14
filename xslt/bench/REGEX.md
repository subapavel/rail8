# The regex package against Saxon

Written by `dev.rail8.xslt.regex.RegexBench` from one run, one thread, JMH average time per operation
(R17: the slowest single call of all its single shots). Ratio is the reference's time over the engine's.
A row slower than the reference fails the run; a row that beats the reference but misses its target is a miss.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Params | Engine | Bytes per op | Saxon 12.4 | Ratio | Target | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R1 | whole match, 22 characters, prepared |  | 60.9 ns ± 7.2 ns | 0.000 | 482.6 ns | 7.9 | 5.0 ×; 0 B | met |
| R2 | whole match, 10 characters, prepared |  | 34.9 ns ± 5.9 ns | 0.000 | 493.5 ns | 14.1 | 5.0 ×; 0 B | met |
| R3 | matches ERROR\|WARN\|FATAL, 120-character lines |  | 272.2 ns ± 23.1 ns | 0.002 | 15.97 µs | 58.7 | 10.0 ×; 0 B | met |
| R4 | matches the e-mail pattern, 80-character lines |  | 170.7 ns ± 40.1 ns | 0.001 | 6.20 µs | 36.3 | 5.0 ×; 0 B | met |
| R5 | every match and both groups, 40-character rows |  | 676.4 ns ± 188.4 ns | 112.005 | 2.44 µs | 3.6 | 8.0 × | miss |
| R6 | every match of ,\s* in 1 MB |  | 10.08 ms ± 1.76 ms | 165.857 | 43.89 ms | 4.4 | 3.0 × | met |
| R7 | matches without a match in 1 MB |  | 23.00 µs ± 6.42 µs | 0.161 | 7.39 ms | 321.4 | 20.0 × | met |
| R8 | every match of the e-mail pattern in 80 KB |  | 252.52 µs ± 42.02 µs | 97.763 | 34.63 ms | 137.1 | 8.0 × | met |
| R8 | the same with three groups |  | 426.55 µs ± 49.24 µs | 122.979 | 32.82 ms | 76.9 | 6.0 × | met |
| R9 | R1 on subjects not ASCII |  | 64.1 ns ± 10.1 ns | 0.000 | 337.5 ns | 5.3 | 2.0 × | met |
| R9 | R4 on subjects not ASCII |  | 261.8 ns ± 74.0 ns | 0.002 | 6.75 µs | 25.8 | 2.0 × | met |
| R9 | R5 on subjects not ASCII |  | 538.7 ns ± 110.7 ns | 112.004 | 4.10 µs | 7.6 | 2.0 × | met |
| R10 | Regexes.computed, cold | R1 | 843.7 ns ± 133.2 ns | 3096.006 | 3.15 µs | 3.7 | 1.0 × | met |
| R10 | Regexes.computed, cold | R15 | 662.4 ns ± 309.0 ns | 2488.005 | 1.11 µs | 1.7 | 1.0 × | met |
| R10 | Regexes.computed, cold | R2 | 629.3 ns ± 45.7 ns | 2496.004 | 1.99 µs | 3.2 | 1.0 × | met |
| R10 | Regexes.computed, cold | R3 | 1.02 µs ± 163.0 ns | 4080.007 | 2.17 µs | 2.1 | 1.0 × | met |
| R10 | Regexes.computed, cold | R4 | 922.7 ns ± 81.5 ns | 3368.006 | 4.02 µs | 4.4 | 1.0 × | met |
| R10 | Regexes.computed, cold | R5 | 777.5 ns ± 95.6 ns | 3152.005 | 2.23 µs | 2.9 | 1.0 × | met |
| R10 | Regexes.computed, cold | R6 | 487.5 ns ± 237.1 ns | 2312.003 | 748.2 ns | 1.5 | 1.0 × | met |
| R10 | Regexes.computed, cold | R7 | 865.7 ns ± 666.6 ns | 2752.006 | 2.31 µs | 2.7 | 1.0 × | met |
| R10 | Regexes.computed, cold | R8 | 1.31 µs ± 291.4 ns | 4024.009 | 4.51 µs | 3.4 | 1.0 × | met |
| R11 | R1 on the VM alone |  | 96.8 ns ± 18.6 ns | 0.001 | 482.6 ns | 5.0 | 2.0 × | met |
| R11 | R4 on the VM alone |  | 1.82 µs ± 161.6 ns | 0.013 | 6.20 µs | 3.4 | 2.0 × | met |
| R11 | R5 on the VM alone |  | 450.6 ns ± 113.3 ns | 112.003 | 2.44 µs | 5.4 | 2.0 × | met |
| R12 | test 4 at 1 MB, prepared | ((a*)*)*c | 49.63 µs ± 8.99 µs | 112.348 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, prepared | ([A-Z]+)-([0-9]+) | 48.50 µs ± 5.96 µs | 112.340 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ((a*)*)*c | 55.18 µs ± 11.27 µs | 11240.388 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ([A-Z]+)-([0-9]+) | 56.40 µs ± 9.44 µs | 13208.396 |  |  | under 100.00 ms | met |
| R13 | Regexes.literal, automata included | R1 | 9.44 µs ± 489.5 ns | 19320.066 | 3.15 µs | 0.3 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R15 | 651.9 ns ± 62.5 ns | 2744.005 | 1.11 µs | 1.7 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R2 | 10.19 µs ± 1.19 µs | 23704.072 | 1.99 µs | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R3 | 18.10 µs ± 978.9 ns | 32656.128 | 2.17 µs | 0.1 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R4 | 10.48 µs ± 1.59 µs | 20728.074 | 4.02 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R5 | 4.87 µs ± 671.1 ns | 14720.034 | 2.23 µs | 0.5 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R6 | 3.54 µs ± 277.1 ns | 11840.025 | 748.2 ns | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R7 | 6.36 µs ± 306.6 ns | 17336.045 | 2.31 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R8 | 10.73 µs ± 1.56 µs | 21456.075 | 4.51 µs | 0.4 | under 200.00 µs | met |
| R14 | R1 under the flag i |  | 61.2 ns ± 4.4 ns | 0.000 | 1.11 µs | 18.1 | 3.0 × | met |
| R14 | R4 under the flag i |  | 184.0 ns ± 27.7 ns | 0.001 | 8.73 µs | 47.4 | 3.0 × | met |
| R15 | matches (\w+) \1, 80-character lines |  | 1.49 µs ± 107.7 ns | 0.010 | 25.02 µs | 16.8 | 2.0 × | met |
| R17 | the first 10 000 calls of R4 computed from cold: the slowest call of 20 single shots (the bound is judged on the median of 60 shots interleaved with the previous code) |  | 2.04 ms ± 0.0 ns | 266304.000 |  |  | under 1.00 ms | miss |
