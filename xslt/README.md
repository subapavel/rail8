# xslt

Rail8's XSLT 3.0 and XPath 3.1 engine, and what measures it. It is built on its own, outside the platform's reactor:
`ci/check xslt` from the repository's root, or `../mvnw verify` here. `ci/check xslt` then runs each test class the
change adds or modifies and that starts threads again and again, for 60 s in one JVM per module (`ci/check help`).

| Module | What it is |
| --- | --- |
| `engine` | The engine, `dev.rail8:rail8-xslt`, module `dev.rail8.xslt`. It reads nothing but the JDK; the build fails on any other dependency of compile, runtime or provided scope. So far it holds the XPath Data Model's values and types, the XPath 3.1 parser, the XML parser (`dev.rail8.xslt.xml`) and the tree it builds (`dev.rail8.xslt.tree`), and the XPath 3.1 evaluator: an `Engine` compiles an expression to an intermediate form (`dev.rail8.xslt.ir`), optimises it and builds closures (`dev.rail8.xslt.run`) that a `Program` runs under its limits of fuel, time, blocked input, call depth and built bytes. Its package `xsl` compiles XSLT 3.0 stylesheets to the same closures: modules, import precedence, `use-when`, static parameters, patterns, modes, templates, XSLT 1.0's behaviour and packages; the instructions of grouping, sorting, numbering, keys, accumulators, iteration, `xsl:try`, `xsl:analyze-string`, `xsl:merge`, `xsl:result-document`, `xsl:evaluate`, schemas and streaming are not there yet and refuse to compile. Its package `cli` is the engine on the command line (see below). Its package `ser`, not exported, is the serializer: the xml, xhtml, html, text, json and adaptive methods with every parameter of Serialization 3.1, in every charset the JVM has, straight to a stream; `fn:serialize` and the `serialized` and `parts` results run on it. The functions on JSON are there: `fn:parse-json` reads JSON text to maps and arrays, `fn:json-to-xml` to the XML representation of JSON, and `fn:xml-to-json` writes that representation back as JSON, each with every option of F&O 3.1. `fn:format-integer`, `fn:format-number`, `fn:format-dateTime`, `fn:format-date` and `fn:format-time` write values by their pictures with the JDK's names of months, days and timezones, in words in English, German, French and Italian, and with the decimal formats of `xsl:decimal-format`; the functions on strings compare by the codepoint collation or the HTML ASCII case-insensitive one, named in a call or as the default collation; the collations of the Unicode Collation Algorithm are not there yet. Functions that read documents, collections and JSON files are not there yet and refuse to run. Its package `regex`, not exported, compiles and runs the regular expressions of XPath 3.1, XSD 1.0 and XSD 1.1: `fn:matches`, `fn:replace`, `fn:tokenize` and `fn:analyze-string` run on it, a constant pattern compiled with the program and a computed one served from the program's cache, each call charged to the run's fuel by the same rule whichever matcher answers; the validator is still to come. Its package `types`, not exported, holds the simple types of XSD 1.0 and 1.1: the built-in ones, restriction by facets, lists and unions, the check of a literal against a type, and XPath's casts to a derived type from a literal or from a value of its primitive. |
| `w3c` | The runners of the W3C suites: QT3 (XPath 3.1), XSLT 3.0, XSD 1.0/1.1 and the XML Conformance Test Suite. A runner reads a suite's catalog, decides from the engine's profile which cases apply, runs each one on a candidate, checks its result and writes a report. |
| `oracle` | The differential oracle, in test scope only: every XPath expression and stylesheet the repository holds, and expressions an XPath fuzzer builds from seeds, run on the engine and on Saxon-HE, and the two answers must be the same: the same value, effective boolean value and strings, or the same error code; for a stylesheet, the same serialized bytes. A divergence the fuzzer finds is shrunk to a small expression. `known.tsv` lists the divergences known on `main`, each with its owner: the issue whose step fixes the engine, a section of `DEVIATIONS.md`, or the clause of XPath 3.1, of its functions and operators or of XSLT 3.0 that lets both answers stand or that Saxon-HE departs from. The list only shrinks: a new divergence fails the build, and so does a listed one that is gone. `target/oracle/divergences.txt` holds the last run's divergences. The fuzzer runs 2 000 seeds; `-Doracle.fuzz=<n>` runs another number to look further, and the run then fails on each divergence the list lacks and each listed case it did not run. A second fuzzer builds expressions over dates, times and durations: their constructors and casts, functions, arithmetic and comparisons, with a few errors on purpose; it runs 2 000 seeds too, `-Doracle.dates=<n>` another number, under the same rule. A case one side cannot run yet (a function not built, a stylesheet) is counted and not compared. |
| `bench` | The baselines: today's `xslt` step and `xpath` conditions on Saxon-HE, in JMH, and the profile of the step. Built with `-Pbench`; see `bench/BASELINES.md` and `bench/PROFILE.md`. `RegexBench` runs the engine's regex package and Saxon's on the same subjects, writes `bench/REGEX.md` and `bench/regex.tsv`, and fails when a row is slower than Saxon (`java -cp bench/target/benchmarks.jar dev.rail8.xslt.regex.RegexBench bench`). `TypesBench` casts to the built-in derived types and checks literals against user types with facets, writes `bench/TYPES.md` and `bench/types.tsv`, and fails when a cast is slower than Saxon's (`java -cp bench/target/benchmarks.jar dev.rail8.xslt.types.TypesBench bench`). `DatesBench` runs date, time and duration expressions on the engine and on Saxon-HE (casts, string values, arithmetic, comparisons, timezone adjustment, component functions, `parse-ietf-date`), writes `bench/DATES.md` and `bench/dates.tsv`, and fails when a row is slower than Saxon (`java -cp bench/target/benchmarks.jar dev.rail8.xslt.DatesBench bench`). `SerializeBench` runs the engine's serializer and Saxon's on the same trees and maps, writes `bench/SERIALIZE.md` and `bench/serialize.tsv`, and fails when a row is slower than Saxon (`java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.SerializeBench bench`). `JsonBench` runs `parse-json`, `xml-to-json` and `json-to-xml` of 1 MB on the engine and on Saxon's XPath, from the input's bytes to the result, writes `bench/JSON.md` and `bench/json.tsv`, and fails when a row is slower than Saxon (`java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.JsonBench bench`). `Gates` runs the XML reader's speed gates: nine alternating forks of each benchmark, each side's median with the 95% interval of the median, written to `gates.md` and `samples.tsv` in the directory it is given (`java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.Gates <directory>`). `Memory` sets the engine's memory against Saxon-HE's on the invoice of 2 kB, 100 kB and 10 MB, the identity transform of 100 kB and 10 MB, the conditions (S2), the compile (S7) and two rows whose output is made deep in the run's templates (`deep-identity-10m`, `deep-records-10m`): three runs, the two sides alternating, each giving the time per operation, the bytes allocated per operation (JMH's GC profiler, `gc.alloc.rate.norm`) and the peak heap; it writes `MEMORY.md` and `memory.tsv` to the directory it is given and fails when the engine's median is above Saxon's for either measure, or, with `--before <tsv>`, when every run of a row is slower than the median before (`java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.Memory bench`). The engine is above Saxon on the two deep rows, so a run of every row exits with status 1; `bench/MEMORY.md` has the numbers. The peak is the smallest heap in which a JVM holding only one side and one row (`MemoryBench.main`) runs the operation 5 times and for 3 s at least, under the serial collector with `-Xms` equal to `-Xmx` and `-Xss16m`: it counts everything the side needs at once, its compiled program and the input included; the output is counted and not kept. It is found by doubling from 64 MiB until a heap passes, then halving the interval to within 256 KiB or 1 %; a heap fails when the JVM runs out of memory or does not end within 120 s. |

## The command line

`dev.rail8.xslt.cli.Main` runs a stylesheet over an XML document and writes its principal result, serialized as its
`xsl:output` says, to standard output; or it evaluates an XPath expression on a document and writes the string value of
each item on a line of its own. Build the engine (from this directory; Java 25):

```sh
../mvnw -q -pl engine -DskipTests install
```

Then save this stylesheet as `partner.xsl`:

```xml
<xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
  <xsl:output indent="yes"/>
  <xsl:param name="partner" select="'ACME'"/>
  <xsl:template match="/Invoice">
    <PartnerInvoice partner="{$partner}" number="{Id}" currency="{Currency}">
      <Total><xsl:value-of select="sum(Lines/Line/(Qty * Price))"/></Total>
      <xsl:apply-templates select="Lines/Line"/>
    </PartnerInvoice>
  </xsl:template>
  <xsl:template match="Line">
    <Item sku="{Sku}" amount="{Qty * Price}"/>
  </xsl:template>
</xsl:stylesheet>
```

and this document as `invoice.xml`:

```xml
<Invoice>
  <Id>9001</Id>
  <Currency>EUR</Currency>
  <Lines>
    <Line><Sku>A-1</Sku><Qty>2</Qty><Price>10.50</Price></Line>
    <Line><Sku>B-7</Sku><Qty>1</Qty><Price>4.25</Price></Line>
  </Lines>
</Invoice>
```

and run:

```sh
java -Xss16m -cp engine/target/rail8-xslt-0.1.0-SNAPSHOT.jar dev.rail8.xslt.cli.Main partner.xsl invoice.xml
```

```xml
<?xml version="1.0" encoding="UTF-8"?>
<PartnerInvoice partner="ACME" number="9001" currency="EUR">
   <Total>25.25</Total>
   <Item sku="A-1" amount="21"/>
   <Item sku="B-7" amount="4.25"/>
</PartnerInvoice>
```

| Command line | What it does |
| --- | --- |
| `Main [options] stylesheet.xsl [input.xml]` | Runs the stylesheet. The input is a file, `-` for standard input, or none: then the stylesheet starts at its template `xsl:initial-template`. The modules it includes and imports are the files of its directory and those under it. |
| `--param name=expression` | A stylesheet parameter; its value is an XPath expression, so a string is quoted: `--param "partner='Globex'"`. |
| `--static name=expression` | A static parameter; its value is an XPath expression too, evaluated before the stylesheet is compiled. |
| `--template name` | Starts at the named template. |
| `--mode name` | Starts in the named mode. |
| `Main --xpath expression [input.xml]` | Evaluates the expression with the document, if any, as its context item. |

`xsl:message`, warnings and errors go to standard error, an error as its code and where it was found. The exit status is
0 on success, 1 on an error of the stylesheet, the expression or the input, and 2 on a wrong command line.

## The stack the engine needs

A run nests at most 5 000 calls (`Limits.frames`), and each nested call is Java frames on the run's thread. Measured on
the four shapes of nested calls in `RunLimitsTest`, a call takes 0.8 to 1.5 KB of stack before the JIT compiles it and
0.25 to 1 KB after, so 5 000 of them need up to 7.3 MB. The engine's host runs it with `-Xss16m`: threads of 16 MiB of
stack, which a virtual thread's stack follows as well. The build runs the tests with it, the W3C runners give each case a
thread of 64 MiB, and the bench gives it to the forks that run the engine. A run whose calls outgrow a smaller stack, or
whose function bodies nest deeper than these, ends with `LIMIT-FRAMES` and leaves nothing half-changed behind it: the
next run on the same engine and the same input runs as if it had not happened. A compile whose expression nests deeper
than its thread's stack holds ends with `LIMIT-DEPTH`, the error of an expression that nests deeper than the parser
allows, and leaves the engine as it was. A class whose static initializer meets the end of the stack stays broken for
the life of the JVM, so the engine, as it loads, initializes each of its classes that has one and the JDK's classes
behind what a run calls: about half a second, once per JVM. A charset that an input's encoding declaration names is
looked up, and its decoder's classes initialized, on a thread of its own the first time an input names it, and the
offsets of a host's time zone as an engine for that host is made, so that only what inputs and hosts use stays in the
heap.

The names of dates are read once per JVM, on a thread of their own, as the first stylesheet that may format a date
compiles. A compile whose read of them, or of a charset, fails ends with `INTERNAL`, and so does a run whose read of a
charset fails, as a `RunError` of kind `INTERNAL`: the engine could not get something it needs from the JVM (its locale
or Unicode data, memory); the stylesheet and the input are not at fault, nothing is left half-changed, and the next
compile or run tries again.

## The W3C suites

The suites are never copied into the repository or modified. `ratchet/suites.tsv` pins each one to a commit, or to the
SHA-256 of the archive it is published as, and
`scripts/fetch-w3c.sh` fetches them into `w3c/target/w3c` (profile `w3c`, or `w3c-saxon`) to run tests only, as the
repository's rule for the W3C suites allows.

| Suite | Repository | Commit | Licence |
| --- | --- | --- | --- |
| QT3 | `w3c/qt3tests` | `201a6e466940cdfc727f4babfedcde5332b9f578` | The W3C's test suite licences, as its `guide/running.html` says: the W3C Test Suite Licence or the 3-clause BSD licence, BSD for development. |
| XSLT 3.0 | `w3c/xslt30-test` | `fddf1cf920087e791f13315d68dfbe874d97dc56` | No statement of its own; the W3C's policy for its test suites applies, the same dual licence. It also holds a copy of docbook-xsl (MIT-style) and a Saxon-JS report viewer under `report/`, which the runner never reads or runs. |
| XSD | `w3c/xsdtests` | `7bc3365c652a322f3d762021b3879eb92dae7e30` | The W3C Document Notice and Licence of 1999 (`00COPYRIGHT`): copies allowed, no right to make modified ones. |
| XML conformance | archive `https://www.w3.org/XML/Test/xmlts20130923.tar.gz` | SHA-256 `9b61db9f5dbffa545f4b8d78422167083a8568c59bd1129f94138f936cf6fc1f` | The W3C's test suite licence, as for the other suites. |

The XSD runner runs the engine as an XSD 1.1 processor with full XPath in conditional type assignment: a case's
expectation for 1.1 is the one checked, and a case for XSD 1.0 alone is reported not run.

The XML conformance runner (`XmlConf`) runs the engine's XML parser over every case of the fifth edition and compares it
with the JDK's SAX parser configured as the platform's `xslt` step configures it. A case without external entities, of
type `not-wf`, `valid` or `invalid`, must be rejected or accepted as its type says; any other case passes when both
parsers agree. Where the Recommendation decides a case otherwise than the JDK, the runner's table names the clause; where
the engine differs from the Recommendation on purpose, `DEVIATIONS.md` says so. On 4 virtual CPUs with JDK 25 it read
2 585 cases: 1 922 that must hold, 350 that follow the reference, 313 of earlier editions only, not run; 2 271 pass, and
the one that fails is a row of `DEVIATIONS.md`.

## The ratchet

`ratchet/<suite>.txt` lists the cases the engine passes; its first line names the suite and the commit the list was made
against. `-Pw3c` runs the engine over the four suites and fails when a listed case no longer passes, or when the list was made
against another commit than the pinned one. When the engine passes more, `Ratchet regen` rewrites the lists from the
reports; it refuses while the check fails, so a list only grows.

`-Pw3c` also runs the QT3 parse round-trip: every applicable expression of QT3 is parsed, printed back as text, parsed
again, and must give the same syntax tree; a case that expects only XPST0003 must fail to parse with it.

It also runs QT3's sets of the functions that read a regular expression (`fn-matches`, `fn-matches.re`, `fn-replace`,
`fn-tokenize`, `fn-analyze-string`) once more for each of the regex package's matchers forced on every pattern it can
run: the backtracking VM, the linear matcher and the automata. Each forced run must pass exactly the cases of those sets
that the normal run passed; its report is `qt3-forced-<matcher>.tsv` beside `qt3.tsv`.

| Suite | Candidate | Pass | Fail | Not run | Not applicable |
| --- | --- | --- | --- | --- | --- |
| QT3 | the engine | 21 388 | 532 | 360 | 9 541 |
| XSLT 3.0 | the engine | 6 530 | 5 202 | 90 | 2 779 |

`ratchet/baseline-saxon-he.tsv` counts, per test set of QT3 and XSLT 3.0, the cases that apply to the engine and the
ones Saxon-HE passes, from `-Pw3c-saxon`; `ratchet/baseline-jdk-xsd.tsv` counts the same for the XSD suite and the JDK's
XSD 1.0 validator, the one the platform's `xsd` step uses today, as Saxon-HE has no validator. A case Saxon-HE cannot run (a schema, a validated source) is a failure there: the engine's bar is
the specifications, not what Saxon-HE implements.

The run that wrote them, on 4 virtual CPUs with JDK 25.0.5, counted:

| Suite | Candidate | Pass | Fail | Not run | Not applicable |
| --- | --- | --- | --- | --- | --- |
| QT3 | Saxon-HE 12.5 | 21 888 | 272 | 120 | 9 541 |
| XSLT 3.0 | Saxon-HE 12.5 | 10 471 | 1 261 | 90 | 2 779 |
| XSD | the JDK's XSD 1.0 validator | 39 767 | 1 908 | 59 | 1 |

Among the JDK validator's failures are the XSD 1.1 schemas it cannot read, and the 92 cases of the `introspection` set, whose schema
imports `xlink.xsd` from www.w3.org: the runner reads files only, never the network.

## QT3's casts to derived types

`-Pw3c` also runs the cases of QT3's `prod-CastExpr.derived` that the `types` package can answer without the evaluator
(`CastSuiteIT`): a literal, a negated literal, a constructor function, `cast as` or `castable as` whose operand is a
literal of a string type or of the target's primitive. Of 159 cases, 76 run here and pass; the other 83 cast between
primitives first, need more of XPath than a literal or need a test environment, and wait for the evaluator.

## The XSD suite's regex set

`-Pw3c` also runs the engine's regex package over the XSD suite's set `MS-Regex2006-07-15` (`msMeta/Regex_w3c.xml`),
from the engine's own tests (`XsdRegexSuiteIT`): each schema's `pattern` is compiled, and each `value` of its instances is
matched, once under the dialect `XSD10` against the case's expectation for XSD 1.0 and once under `XSD11` against the
one for 1.1. Where a case gives an expectation per version of Unicode, the newest counts. A schema expected invalid must
fail to compile; an instance expected valid must match in every value, and one expected invalid must fail to match in
at least one. `ratchet/regex-xsd10.txt` and `ratchet/regex-xsd11.txt` list the cases that pass, under the same rule as the
other lists (`-Dregex.regen=true` rewrites them); each run writes the failures with their reasons to
`engine/target/regex-xsd/`.

| Dialect | Pass | Fail |
| --- | --- | --- |
| `XSD10` | 3 960 | 46 |
| `XSD11` | 3 992 | 30 |

The cases that fail, and why:

| Cases | Dialects | Why |
| --- | --- | --- |
| `p2`, `p4`, `p7`, `reDE3`, `reDE4`, `reDF3`, `reDF5`, `reDH7a` (instances) | both | The instance is invalid by its base type (`integer` and its bounds, `dateTime`, `time`, `IDREF`); every value matches the pattern, which is all the regex package checks. |
| `reJ11`, `reJ13`, `reJ19`, `reJ21`, `reJ23`, `reJ25`, `reJ29`, `reJ31`, `reJ33`, `reJ35`, `reJ61`, `reJ69`, `reJ75`, `reJ77`, `reL98`, `reL99`, `reM98`, `reN99`, `reS21`, `reS42`, `reT63`, `reT84` (instances) | both | Supplementary characters matched by a category, `\d`, `\D` or `PrivateUse`. The suite expects the instance invalid, under the status `queried` (W3C bug 4113); by the Unicode database and the block table of XSD 1.0 each value matches. |
| `reF20` to `reF23`, `reG26` to `reG33`, `reH19` to `reH21` (schemas) | `XSD10` | Hyphens after a range, such as `[a-c-1-4]`: XSD 1.0 expects an error, while the engine follows the hyphen rules of XSD 1.1 in every dialect, as XSD 1.1 gives them as the clear form of what XSD 1.0 meant. |
| `reZ006i` (instance) | `XSD10` | `\c` on U+0346: the suite expects it to match by the name characters of XML 1.0 Fifth Edition, while `XSD10` uses those of XML 1.0 Second Edition, Appendix B, as XSD 1.0 says. |
