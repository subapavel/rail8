# Sorting, grouping, keys and numbering against Saxon

Written by `dev.rail8.xslt.bench.InstructionsBench` from one run, one thread, JMH average time per operation,
from an invoice of 1 MB in bytes to the serialized result, both sides running the same stylesheet. Ratio is
the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| N1 | xsl:sort of every line by two keys, a number descending and a string | 15.11 ± 9.26 ms | 13241472 | 31.95 ms | 14778404 | 2.11 | met |
| N2 | xsl:for-each-group group-by of every line, the groups sorted, counted and summed | 7.89 ± 4.48 ms | 10376696 | 29.70 ms | 9396986 | 3.76 | met |
| N3 | xsl:for-each-group group-starting-with, a group every five lines | 7.00 ± 1.02 ms | 12418354 | 30.09 ms | 12728627 | 4.30 | met |
| N4 | xsl:for-each-group group-adjacent, a group every five lines | 7.21 ± 3.39 ms | 11442403 | 28.64 ms | 14691944 | 3.97 | met |
| N5 | fn:key once for every line, over an index of every line by its price | 17.25 ± 4.97 ms | 19798620 | 33.12 ms | 43879154 | 1.92 | met |
| N6 | xsl:number of every line, level single | 7.90 ± 2.08 ms | 14680385 | 2840.46 ms | 2931889904 | 359.50 | met |
| N7 | xsl:number of every line, level any, counting lines and their prices | 12.35 ± 6.11 ms | 19055853 | 6085.15 ms | 14554621208 | 492.89 | met |
| N8 | xsl:number of every price, level multiple with a format | 16.38 ± 9.33 ms | 31383707 | 984.14 ms | 2945951878 | 60.08 | met |
