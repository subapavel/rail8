# Sorting, grouping, keys and numbering against Saxon

Written by `dev.rail8.xslt.bench.InstructionsBench` from one run, one thread, JMH average time per operation,
from an invoice of 1 MB in bytes to the serialized result, both sides running the same stylesheet. Ratio is
the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| N1 | xsl:sort of every line by two keys, a number descending and a string | 12.20 ± 1.45 ms | 13988484 | 27.59 ms | 13540852 | 2.26 | met |
| N2 | xsl:for-each-group group-by of every line, the groups sorted, counted and summed | 7.03 ± 1.61 ms | 10503706 | 22.02 ms | 9770135 | 3.13 | met |
| N3 | xsl:for-each-group group-starting-with, a group every five lines | 6.42 ± 3.06 ms | 12493430 | 21.50 ms | 12728188 | 3.35 | met |
| N4 | xsl:for-each-group group-adjacent, a group every five lines | 5.91 ± 0.83 ms | 11567226 | 25.19 ms | 14741515 | 4.26 | met |
| N5 | fn:key once for every line, over an index of every line by its price | 14.19 ± 1.81 ms | 20048049 | 29.07 ms | 44128278 | 2.05 | met |
| N6 | xsl:number of every line, level single | 7.40 ± 0.96 ms | 18164069 | 2626.89 ms | 2932263224 | 354.75 | met |
| N7 | xsl:number of every line, level any, counting lines and their prices | 10.71 ± 4.65 ms | 23908879 | 5321.26 ms | 14554621208 | 496.81 | met |
| N8 | xsl:number of every price, level multiple with a format | 15.42 ± 2.18 ms | 37214275 | 841.63 ms | 2946694220 | 54.57 | met |
