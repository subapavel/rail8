# The functions on JSON against Saxon

Written by `dev.rail8.xslt.bench.JsonBench` from one run, one thread, JMH average time per operation, from
the input's bytes to the result, both sides evaluating the same XPath expression. MB/s is the input's size
over the time. Ratio is the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | MB/s | Bytes per op | Saxon 12.4 | MB/s | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| J1 | parse-json of 1 MB of JSON, read twice: the number of lines and the first line | 17.61 ± 6.15 ms | 57 | 23530181 | 55.13 ms | 18 | 71747600 | 3.13 | met |
| J2 | xml-to-json of 1 MB in the XPath JSON vocabulary | 4.96 ± 1.61 ms | 202 | 3243915 | 34.84 ms | 29 | 38738495 | 7.03 | met |
| J3 | json-to-xml of 1 MB of JSON, its elements counted | 19.92 ± 33.60 ms | 50 | 21863157 | 55.27 ms | 18 | 74110758 | 2.77 | met |
