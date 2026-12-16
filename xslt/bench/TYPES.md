# Simple types against Saxon

Written by `dev.rail8.xslt.types.TypesBench` from one run, one thread, JMH average time per operation.
Ratio is the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| T1 | xs:int from a literal | 18.9 ± 2.3 ns | 32.0 | 29.5 ns | 48.0 | 1.56 | met |
| T2 | xs:byte from a literal | 14.7 ± 0.8 ns | 32.0 | 17.1 ns | 46.1 | 1.16 | met |
| T3 | xs:unsignedShort from a literal | 16.0 ± 2.2 ns | 32.0 | 23.6 ns | 48.0 | 1.48 | met |
| T4 | xs:token from a literal with spaces to collapse | 66.3 ± 15.4 ns | 126.3 | 530.1 ns | 188.9 | 7.99 | met |
| T5 | xs:NCName from a literal | 68.5 ± 29.3 ns | 24.0 | 130.8 ns | 24.0 | 1.91 | met |
| T6 | xs:language from a literal | 125.9 ± 31.1 ns | 408.0 | 869.2 ns | 1457.0 | 6.90 | met |
| T7 | xs:dateTimeStamp from a literal | 120.2 ± 65.9 ns | 80.0 | 502.7 ns | 904.0 | 4.18 | met |
| T8 | xs:dayTimeDuration from a literal | 98.1 ± 36.2 ns | 40.0 | 437.7 ns | 608.0 | 4.46 | met |
| T9 | xs:NMTOKENS from a literal of four tokens | 147.1 ± 20.6 ns | 376.0 | 209.1 ns | 744.0 | 1.42 | met |
| T10 | xs:int from an invalid literal | 74.6 ± 12.2 ns | 168.0 | 101.1 ns | 552.0 | 1.36 | met |
| T11 | xs:integer value to xs:byte | 6.8 ± 0.8 ns | 32.0 | 24.1 ns | 72.0 | 3.54 | met |
| T12 | xs:decimal value to xs:int | 11.5 ± 2.7 ns | 32.0 | 35.1 ns | 120.6 | 3.06 | met |
| T13 | xs:dateTime value to xs:dateTimeStamp | 15.6 ± 2.2 ns | 48.0 | 78.5 ns | 376.0 | 5.05 | met |
| U1 | price: decimal, totalDigits 10, fractionDigits 2, minInclusive 0 | 112.7 ± 49.1 ns | 272.0 |  |  |  | reported |
| U2 | code: string, pattern [A-Z]{2}[0-9]{6}, maxLength 8 | 49.8 ± 14.2 ns | 24.0 |  |  |  | reported |
| U3 | token, enumeration of 50 values | 19.6 ± 2.5 ns | 24.0 |  |  |  | reported |
| U4 | union of xs:int and xs:date | 65.1 ± 13.8 ns | 196.5 |  |  |  | reported |
| U5 | list of xs:int, length 3 | 123.4 ± 15.2 ns | 360.0 |  |  |  | reported |
