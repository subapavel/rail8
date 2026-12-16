# The functions on JSON against Saxon

Written by `dev.rail8.xslt.bench.JsonBench` from one run, one thread, JMH average time per operation, from
the input's bytes to the result, both sides evaluating the same XPath expression. MB/s is the input's size
over the time. Ratio is the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | MB/s | Bytes per op | Saxon 12.4 | MB/s | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| J1 | parse-json of 1 MB of JSON, read twice: the number of lines and the first line (S6a) | 15.54 ± 2.94 ms | 64 | 23529164 | 48.64 ms | 21 | 71747371 | 3.13 | met |
| J2 | xml-to-json of 1 MB in the XPath JSON vocabulary (S6b) | 5.15 ± 2.62 ms | 194 | 3243869 | 34.11 ms | 29 | 37540862 | 6.62 | met |
| J3 | json-to-xml of 1 MB of JSON, its elements counted | 14.04 ± 3.66 ms | 71 | 21863091 | 54.90 ms | 18 | 75294445 | 3.91 | met |
