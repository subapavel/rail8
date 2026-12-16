# Simple types against Saxon

Written by `dev.rail8.xslt.types.TypesBench` from one run, one thread, JMH average time per operation.
Ratio is the reference's time over the engine's. A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| T1 | xs:int from a literal | 26.8 ± 9.3 ns | 32.0 | 31.5 ns | 48.0 | 1.17 | met |
| T2 | xs:byte from a literal | 16.7 ± 3.0 ns | 32.0 | 19.9 ns | 46.1 | 1.20 | met |
| T3 | xs:unsignedShort from a literal | 17.9 ± 3.9 ns | 32.0 | 26.3 ns | 48.0 | 1.47 | met |
| T4 | xs:token from a literal with spaces to collapse | 69.4 ± 10.3 ns | 126.3 | 553.8 ns | 188.9 | 7.98 | met |
| T5 | xs:NCName from a literal | 45.0 ± 15.3 ns | 24.0 | 147.3 ns | 24.0 | 3.28 | met |
| T6 | xs:language from a literal | 126.6 ± 65.3 ns | 408.0 | 862.5 ns | 1457.0 | 6.81 | met |
| T7 | xs:dateTimeStamp from a literal | 123.6 ± 33.4 ns | 80.0 | 581.2 ns | 904.0 | 4.70 | met |
| T8 | xs:dayTimeDuration from a literal | 104.2 ± 46.5 ns | 40.0 | 393.7 ns | 560.0 | 3.78 | met |
| T9 | xs:NMTOKENS from a literal of four tokens | 185.7 ± 53.2 ns | 376.0 | 218.3 ns | 744.0 | 1.18 | met |
| T10 | xs:int from an invalid literal | 68.3 ± 21.1 ns | 120.0 | 96.4 ns | 552.0 | 1.41 | met |
| T11 | xs:integer value to xs:byte | 7.5 ± 1.5 ns | 32.0 | 26.2 ns | 72.0 | 3.47 | met |
| T12 | xs:decimal value to xs:int | 11.9 ± 0.7 ns | 32.0 | 34.8 ns | 120.6 | 2.94 | met |
| T13 | xs:dateTime value to xs:dateTimeStamp | 15.8 ± 2.0 ns | 48.0 | 76.1 ns | 376.0 | 4.80 | met |
| U1 | price: decimal, totalDigits 10, fractionDigits 2, minInclusive 0 | 111.1 ± 14.3 ns | 272.0 |  |  |  | reported |
| U2 | code: string, pattern [A-Z]{2}[0-9]{6}, maxLength 8 | 41.1 ± 10.0 ns | 24.0 |  |  |  | reported |
| U3 | token, enumeration of 50 values | 18.5 ± 0.5 ns | 24.0 |  |  |  | reported |
| U4 | union of xs:int and xs:date | 61.6 ± 9.9 ns | 165.0 |  |  |  | reported |
| U5 | list of xs:int, length 3 | 107.9 ± 26.7 ns | 360.0 |  |  |  | reported |
