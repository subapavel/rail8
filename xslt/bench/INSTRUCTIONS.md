# Sorting, grouping, keys and numbering against Saxon

Written by `dev.rail8.xslt.bench.InstructionsBench` from one run, one thread, JMH average time per operation,
from an invoice of 1 MB in bytes to the serialized result, both sides running the same stylesheet. Ratio is
the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| N1 | xsl:sort of every line by two keys, a number descending and a string | 13.44 ± 2.06 ms | 13988492 | 29.90 ms | 14778337 | 2.22 | met |
| N2 | xsl:for-each-group group-by of every line, the groups sorted, counted and summed | 7.02 ± 1.28 ms | 10503707 | 22.46 ms | 9383645 | 3.20 | met |
| N3 | xsl:for-each-group group-starting-with, a group every five lines | 6.84 ± 2.02 ms | 12866729 | 23.03 ms | 12728997 | 3.37 | met |
| N4 | xsl:for-each-group group-adjacent, a group every five lines | 5.77 ± 0.48 ms | 11567201 | 24.86 ms | 14741370 | 4.30 | met |
| N5 | fn:key once for every line, over an index of every line by its price | 14.25 ± 1.17 ms | 20048050 | 31.06 ms | 44624945 | 2.18 | met |
| N6 | xsl:number of every line, level single | 4.99 ± 1.28 ms | 7961004 | 2662.70 ms | 2932263224 | 533.95 | met |
| N7 | xsl:number of every line, level any, counting lines and their prices | 7.82 ± 3.27 ms | 13207529 | 5271.82 ms | 14553874574 | 674.40 | met |
| N8 | xsl:number of every price, level multiple with a format | 11.74 ± 3.09 ms | 26014647 | 907.97 ms | 2947068249 | 77.32 | met |
