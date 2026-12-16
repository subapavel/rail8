# Dates, times and durations against Saxon

Written by `dev.rail8.xslt.DatesBench` from one run, one thread, JMH average time per operation. Each
operation evaluates the row's expression over 1 000 values. Ratio is the reference's time over the engine's.
A row slower than the reference fails the run.

- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20
- Processors: 4

| Row | Work | Expression | Engine | Bytes per op | Saxon 12.4 | Its bytes per op | Ratio | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| D1 | parse-ietf-date of HTTP dates | `max($h ! parse-ietf-date(.))` | 109.8 ± 29.6 µs | 112625 | 2041.8 µs | 9266910 | 18.60 | met |
| D2 | xs:dateTime from a string | `max($s ! xs:dateTime(.))` | 97.1 ± 17.9 µs | 72601 | 384.7 µs | 907643 | 3.96 | met |
| D3 | xs:dateTime to a string | `sum($d ! string-length(string(.)))` | 55.2 ± 38.9 µs | 158136 | 94.6 µs | 407609 | 1.71 | met |
| D4 | xs:dateTime plus a xs:dayTimeDuration | `max($d ! (. + xs:dayTimeDuration('P1DT12H15M30.5S')))` | 43.7 ± 20.9 µs | 40600 | 222.8 µs | 1104586 | 5.10 | met |
| D5 | xs:dateTime plus a xs:yearMonthDuration, at the end of a month | `max($d ! (. + xs:yearMonthDuration('P1Y1M')))` | 26.6 ± 10.7 µs | 40600 | 38.2 µs | 147432 | 1.44 | met |
| D6 | xs:dateTime minus xs:dateTime, summed | `sum($d ! (. - xs:dateTime('2000-01-01T00:00:00Z')))` | 154.8 ± 102.9 µs | 696929 | 756.6 µs | 3196752 | 4.89 | met |
| D7 | a duration's ratio to an hour | `sum($d ! ((. - xs:dateTime('2000-01-01T00:00:00Z')) div xs:dayTimeDuration('PT1H')))` | 235.3 ± 42.1 µs | 904674 | 510.0 µs | 2139890 | 2.17 | met |
| D8 | comparison across timezones and without one | `count($d[. lt xs:dateTime('2020-06-15T12:00:00')])` | 8.7 ± 2.2 µs | 472 | 29.9 µs | 66240 | 3.45 | met |
| D9 | adjust-dateTime-to-timezone | `max($d ! adjust-dateTime-to-timezone(., xs:dayTimeDuration('-PT5H')))` | 26.7 ± 4.6 µs | 46392 | 43.1 µs | 188737 | 1.61 | met |
| D10 | year, month, day and hours of a xs:dateTime | `sum($d ! (year-from-dateTime(.) + month-from-dateTime(.) + day-from-dateTime(.) + hours-from-dateTime(.)))` | 58.4 ± 8.1 µs | 128656 | 94.3 µs | 252921 | 1.62 | met |
| D11 | sort of xs:dateTime values | `sort($d)[last()]` | 209.1 ± 32.6 µs | 48737 | 268.5 µs | 727514 | 1.28 | met |
| D12 | xs:date of a xs:dateTime, and its distinct values | `count(distinct-values($d ! xs:date(.)))` | 30.6 ± 2.3 µs | 73536 | 48.7 µs | 125432 | 1.59 | met |
