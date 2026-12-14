# The regex package against Saxon

Written by `dev.rail8.xslt.regex.RegexBench` from one run, one thread, JMH average time per operation
(R17: the slowest single call of all its single shots). Ratio is the reference's time over the engine's.
A row slower than the reference fails the run; a row that beats the reference but misses its target is a miss.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Params | Engine | Bytes per op | Saxon 12.4 | Ratio | Target | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R1 | whole match, 22 characters, prepared |  | 82.9 ns ± 12.9 ns | 0.001 | 470.6 ns | 5.7 | 5.0 ×; 0 B | met |
| R2 | whole match, 10 characters, prepared |  | 40.4 ns ± 6.4 ns | 0.000 | 474.9 ns | 11.8 | 5.0 ×; 0 B | met |
| R3 | matches ERROR\|WARN\|FATAL, 120-character lines |  | 268.3 ns ± 36.7 ns | 0.002 | 14.67 µs | 54.7 | 10.0 ×; 0 B | met |
| R4 | matches the e-mail pattern, 80-character lines |  | 187.1 ns ± 7.9 ns | 0.001 | 6.05 µs | 32.4 | 5.0 ×; 0 B | met |
| R5 | every match and both groups, 40-character rows |  | 640.3 ns ± 75.6 ns | 104.004 | 3.66 µs | 5.7 | 8.0 × | miss |
| R6 | every match of ,\s* in 1 MB |  | 11.45 ms ± 855.35 µs | 167.539 | 23.07 ms | 2.0 | 3.0 × | miss |
| R7 | matches without a match in 1 MB |  | 2.30 ms ± 330.06 µs | 16.088 | 6.59 ms | 2.9 | 20.0 × | miss |
| R8 | every match of the e-mail pattern in 80 KB |  | 271.75 µs ± 25.96 µs | 89.894 | 32.60 ms | 120.0 | 8.0 × | met |
| R8 | the same with three groups |  | 421.45 µs ± 63.95 µs | 114.943 | 30.07 ms | 71.3 | 6.0 × | met |
| R9 | R1 on subjects not ASCII |  | 87.0 ns ± 24.9 ns | 0.001 | 659.7 ns | 7.6 | 2.0 × | met |
| R9 | R4 on subjects not ASCII |  | 295.3 ns ± 70.0 ns | 0.002 | 2.79 µs | 9.4 | 2.0 × | met |
| R9 | R5 on subjects not ASCII |  | 668.7 ns ± 84.6 ns | 104.005 | 3.88 µs | 5.8 | 2.0 × | met |
| R10 | Regexes.computed, cold | R1 | 785.0 ns ± 127.8 ns | 3024.006 | 2.95 µs | 3.8 | 1.0 × | met |
| R10 | Regexes.computed, cold | R15 | 559.0 ns ± 110.5 ns | 2344.004 | 1.14 µs | 2.0 | 1.0 × | met |
| R10 | Regexes.computed, cold | R2 | 654.9 ns ± 83.2 ns | 2560.005 | 1.94 µs | 3.0 | 1.0 × | met |
| R10 | Regexes.computed, cold | R3 | 1.05 µs ± 73.2 ns | 3744.007 | 2.05 µs | 2.0 | 1.0 × | met |
| R10 | Regexes.computed, cold | R4 | 1.01 µs ± 293.6 ns | 3432.007 | 3.78 µs | 3.8 | 1.0 × | met |
| R10 | Regexes.computed, cold | R5 | 768.4 ns ± 112.2 ns | 3112.005 | 2.17 µs | 2.8 | 1.0 × | met |
| R10 | Regexes.computed, cold | R6 | 440.6 ns ± 89.1 ns | 2240.003 | 724.4 ns | 1.6 | 1.0 × | met |
| R10 | Regexes.computed, cold | R7 | 655.2 ns ± 119.8 ns | 2744.005 | 2.29 µs | 3.5 | 1.0 × | met |
| R10 | Regexes.computed, cold | R8 | 1.14 µs ± 148.3 ns | 4064.008 | 4.37 µs | 3.8 | 1.0 × | met |
| R11 | R1 on the VM alone |  | 84.7 ns ± 22.0 ns | 0.001 | 470.6 ns | 5.6 | 2.0 × | met |
| R11 | R4 on the VM alone |  | 1.68 µs ± 295.7 ns | 0.012 | 6.05 µs | 3.6 | 2.0 × | met |
| R11 | R5 on the VM alone |  | 422.7 ns ± 128.9 ns | 104.003 | 3.66 µs | 8.7 | 2.0 × | met |
| R12 | test 4 at 1 MB, prepared | ((a*)*)*c | 3.78 ms ± 240.37 µs | 130.261 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, prepared | ([A-Z]+)-([0-9]+) | 3.89 ms ± 356.86 µs | 131.062 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ((a*)*)*c | 3.71 ms ± 597.94 µs | 11139.371 |  |  | under 100.00 ms | met |
| R12 | test 4 at 1 MB, cold | ([A-Z]+)-([0-9]+) | 3.88 ms ± 363.25 µs | 13416.981 |  |  | under 100.00 ms | met |
| R13 | Regexes.literal, automata included | R1 | 7.60 µs ± 693.1 ns | 15616.053 | 2.95 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R15 | 547.2 ns ± 197.0 ns | 2208.004 | 1.14 µs | 2.1 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R2 | 9.73 µs ± 1.12 µs | 21368.068 | 1.94 µs | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R3 | 18.02 µs ± 778.4 ns | 29336.127 | 2.05 µs | 0.1 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R4 | 9.37 µs ± 675.6 ns | 18320.066 | 3.78 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R5 | 4.39 µs ± 295.3 ns | 12496.031 | 2.17 µs | 0.5 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R6 | 3.16 µs ± 356.8 ns | 9848.022 | 724.4 ns | 0.2 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R7 | 5.80 µs ± 1.03 µs | 14920.041 | 2.29 µs | 0.4 | under 200.00 µs | met |
| R13 | Regexes.literal, automata included | R8 | 9.60 µs ± 913.9 ns | 18952.067 | 4.37 µs | 0.5 | under 200.00 µs | met |
| R14 | R1 under the flag i |  | 79.1 ns ± 12.9 ns | 0.001 | 1.33 µs | 16.8 | 3.0 × | met |
| R14 | R4 under the flag i |  | 198.8 ns ± 30.7 ns | 0.001 | 9.93 µs | 50.0 | 3.0 × | met |
| R15 | matches (\w+) \1, 80-character lines |  | 1.45 µs ± 163.0 ns | 0.010 | 24.21 µs | 16.7 | 2.0 × | met |
| R17 | slowest of the first 10 000 calls of R4, computed from cold |  | 316.88 µs ± 0.0 ns | 266400.000 |  |  | under 1.00 ms | met |
