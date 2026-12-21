# Sorting, grouping, keys and numbering against Saxon

Written by `dev.rail8.xslt.bench.InstructionsBench` from one run, one thread, JMH average time per operation,
from an invoice of 1 MB in bytes to the serialized result, both sides running the same stylesheet. Ratio is
the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| N1 | xsl:sort of every line by two keys, a number descending and a string | 12.07 ± 1.73 ms | 13988483 | 26.26 ms | 13540827 | 2.18 | met |
| N2 | xsl:for-each-group group-by of every line, the groups sorted, counted and summed | 6.89 ± 0.65 ms | 10503705 | 21.56 ms | 9021925 | 3.13 | met |
| N3 | xsl:for-each-group group-starting-with, a group every five lines | 6.07 ± 0.38 ms | 12493426 | 21.08 ms | 12728219 | 3.47 | met |
| N4 | xsl:for-each-group group-adjacent, a group every five lines | 5.89 ± 0.51 ms | 11567202 | 22.92 ms | 14243496 | 3.89 | met |
| N5 | fn:key once for every line, over an index of every line by its price | 16.51 ± 2.54 ms | 20050222 | 28.55 ms | 44625118 | 1.73 | met |
| N6 | xsl:number of every line, level single | 7.67 ± 1.51 ms | 19781792 | 2656.99 ms | 2932263224 | 346.56 | met |
| N7 | xsl:number of every line, level any, counting lines and their prices | 9.22 ± 1.23 ms | 23162228 | 5430.04 ms | 14554621214 | 588.65 | met |
| N8 | xsl:number of every price, level multiple with a format | 16.62 ± 1.52 ms | 39080883 | 925.88 ms | 2947441562 | 55.71 | met |
