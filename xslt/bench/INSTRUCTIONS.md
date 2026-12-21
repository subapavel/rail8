# Sorting, grouping, keys and numbering against Saxon

Written by `dev.rail8.xslt.bench.InstructionsBench` from one run, one thread, JMH average time per operation,
from an invoice of 1 MB in bytes to the serialized result, both sides running the same stylesheet. Ratio is
the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| N1 | xsl:sort of every line by two keys, a number descending and a string | 15.84 ± 15.53 ms | 13241478 | 25.75 ms | 13540886 | 1.63 | met |
| N2 | xsl:for-each-group group-by of every line, the groups sorted, counted and summed | 8.63 ± 6.92 ms | 10376703 | 20.94 ms | 9019108 | 2.43 | met |
| N3 | xsl:for-each-group group-starting-with, a group every five lines | 7.30 ± 1.96 ms | 12418356 | 22.84 ms | 12728257 | 3.13 | met |
| N4 | xsl:for-each-group group-adjacent, a group every five lines | 5.81 ± 0.59 ms | 11442393 | 21.83 ms | 14318112 | 3.76 | met |
| N5 | fn:key once for every line, over an index of every line by its price | 13.48 ± 1.66 ms | 19425276 | 30.90 ms | 44002925 | 2.29 | met |
| N6 | xsl:number of every line, level single | 6.17 ± 1.16 ms | 13311547 | 2843.60 ms | 2931516590 | 461.05 | met |
| N7 | xsl:number of every line, level any, counting lines and their prices | 8.51 ± 2.45 ms | 18558063 | 5837.24 ms | 14554247888 | 686.20 | met |
| N8 | xsl:number of every price, level multiple with a format | 13.69 ± 7.16 ms | 28894886 | 937.61 ms | 2946335993 | 68.50 | met |
