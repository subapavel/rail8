# xslt

Rail8's XSLT 3.0 and XPath 3.1 engine, and what measures it. It is built on its own, outside the platform's reactor:
`ci/check xslt` from the repository's root, or `../mvnw verify` here.

| Module | What it is |
| --- | --- |
| `engine` | The engine, `dev.rail8:rail8-xslt`, module `dev.rail8.xslt`. It reads nothing but the JDK; the build fails on any other dependency of compile, runtime or provided scope. It holds no type yet. |
| `w3c` | The runners of the W3C suites: QT3 (XPath 3.1) and XSLT 3.0. A runner reads a suite's catalog, decides from the engine's profile which cases apply, runs each one on a candidate, checks its result and writes a report. |
| `bench` | The baselines: today's `xslt` step and `xpath` conditions on Saxon-HE, in JMH, and the profile of the step. Built with `-Pbench`; see `bench/BASELINES.md` and `bench/PROFILE.md`. |

## The W3C suites

The suites are never copied into the repository. `ratchet/suites.tsv` pins each one to a commit, and
`scripts/fetch-w3c.sh` fetches them into `w3c/target/w3c` (profile `w3c`, or `w3c-saxon`). Both are under the W3C's test
suite licence, which offers the 3-clause BSD licence for development. The XSD suite is not used: its licence allows no
modified copy, and it is not one of the licences this repository takes.

## The ratchet

`ratchet/<suite>.txt` lists the cases the engine passes; its first line names the suite and the commit the list was made
against. `-Pw3c` runs the engine over both suites and fails when a listed case no longer passes, or when the list was made
against another commit than the pinned one. When the engine passes more, `Ratchet regen` rewrites the lists from the
reports; it refuses while the check fails, so a list only grows.

`ratchet/baseline-saxon-he.tsv` counts, per test set, the cases that apply to the engine and the ones Saxon-HE passes,
from `-Pw3c-saxon`. A case Saxon-HE cannot run (a schema, a validated source) is a failure there: the engine's bar is
the specifications, not what Saxon-HE implements.
