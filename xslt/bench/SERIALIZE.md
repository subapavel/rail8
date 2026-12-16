# The serializer against Saxon

Written by `dev.rail8.xslt.bench.SerializeBench` from one run, one thread, JMH average time per operation,
to a stream that only counts. Ratio is the reference's time over the engine's. A row slower than the
reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| W1 | xml, 100 KB invoice | 299.1 ± 108.2 µs | 12698 | 1188.9 µs | 536882 | 3.97 | met |
| W2 | xml indented, 100 KB invoice | 430.1 ± 190.5 µs | 164787 | 1392.1 µs | 537127 | 3.24 | met |
| W3 | xml, 100 KB invoice with prefixes, attributes and characters beyond ASCII | 237.6 ± 24.6 µs | 14770 | 779.4 µs | 873119 | 3.28 | met |
| W4 | xml in US-ASCII, the same invoice: every character beyond ASCII a reference | 365.8 ± 92.3 µs | 131043 | 2412.2 µs | 1511810 | 6.59 | met |
| W5 | html 5, 100 KB invoice | 505.8 ± 119.3 µs | 316212 | 2237.8 µs | 1119212 | 4.42 | met |
| W6 | xhtml indented, 100 KB invoice | 573.4 ± 266.4 µs | 13556 | 1685.3 µs | 1599120 | 2.94 | met |
| W7 | text, 100 KB invoice | 44.1 ± 13.3 µs | 11088 | 154.0 µs | 30937 | 3.49 | met |
| W8 | xml, 2 KB invoice | 10.2 ± 1.9 µs | 11984 | 28.3 µs | 41776 | 2.78 | met |
| W9 | xml, 20 MB invoice | 60865.8 ± 18962.8 µs | 130678 | 257906.3 µs | 97618903 | 4.24 | met |
| W10 | json, an array of 2 000 maps of five entries | 1153.9 ± 140.0 µs | 1707074 | 4700.5 µs | 4550420 | 4.07 | met |
| W11 | json indented, the same maps | 1672.3 ± 226.2 µs | 2203532 | 6313.3 µs | 6310333 | 3.78 | met |
| W12 | adaptive, the same maps | 946.3 ± 145.8 µs | 699010 | 7251.5 µs | 14670605 | 7.66 | met |
