# Deviations from the reference jq

Behaviours where the engine differs from the reference jq (1.8.2) on purpose, each with its reason and the
decision that made it. A difference not listed here is a bug. Every row is pinned by an oracle case or a named test
that checks both columns. The row format is ADR-0020's; a row gains its `case` column in the
ticket that writes its pinning case. A row's `case` cell names the case and its slug, as
`` `<case id>` (`deviation <slug>`) ``; the differential runner refuses a slug no row names.

## Path expressions accept only navigation (ADR-0007, issue #6)

`path(f)`, `paths`, `|=` and the other assignments accept a path result only if it comes from the
tracked position through navigation steps and input-preserving control flow, or from the `foreach`
item variable. jq also accepts some other forms; the engine raises "Invalid path expression" for them:

| filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- |
| `[1] \| path(. as [$a] \| $a)` | `[0]` | error |
| `{"a":1} \| path(.a \| . as $v \| $v)` | `["a"]` | error |
| `{"a":true} \| path(.a \| true)` | `["a"]` | error |
| `{"k":"x"} \| [path(.k \| tostring)]` | `[["k"]]` | error |
| `{"k":"x"} \| [path(.k \| @text)]` | `[["k"]]` | error |
| `{"k":1} \| [path(.k \| tonumber)]` | `[["k"]]` | error |
| `{"k":[1]} \| [path(.k \| delpaths([]))]` | `[["k"]]` | error |
| `{"k":[1]} \| [path(.k \| setpath([]; .))]` | `[["k"]]` | error |
| `{"k":true} \| [path(.k \| not \| not)]` | `[["k"]]` | error |
| `{"k":"xy"} \| [path(.k \| trim)]` | `[["k"]]` | error |
| `{"k":"xy"} \| [path(.k \| ltrim)]` | `[["k"]]` | error |
| `{"k":"xy"} \| [path(.k \| rtrim)]` | `[["k"]]` | error |
| `{"k":null} \| [path(.k \| tojson \| fromjson)]` | `[["k"]]` | error |
| `{"k":true} \| [path(.k \| toboolean)]` | `[["k"]]` | error |
| `{"k":"x"} \| [path(.k \| format("text"))]` | `[["k"]]` | error |
| `[[5],[6]] \| [path(foreach .[] as $x ?// [$x] (0;1;$x))]` | `[[0],[1]]` | error |
| `null \| path(reduce 0 as $i (.; .))` | `[]` | error |
| `[[1],[2]] \| path(foreach (0,1) as $i (.; .; .[$i]))` | `[0]`, `[1]` | error |
| `{"a":{"a":1}} \| [path(reduce 0 as $i (.; .a) \| empty)]` | `[]` | error |
| `[[1],[2]] \| [path(foreach .[] as [$a] (0; 1; $a))]` | `[[0,0],[1,0]]` | error |
| `[[5],[6]] \| [path(foreach .[] as $x (0; $x; .))]` | `[[0],[1]]` | error |
| `[1,2] \| path(. as [$a,$b] \| $a)` | error "…element 0 of [1,2]" | error "…element 1 of [1,2]" |
| `["x","y"] \| (. as [$v] ?// $v \| if ($v\|type)=="string" then $v else .[1] end) \|= "Z"` | `["Z","y"]` | `["x","Z"]` |

The `foreach (0,1)` and `reduce … .a` rows keep the `reduce`/`foreach` state untracked
(ADR-0010): jq restores its one current path at every return to the source, so a state path never
survives an iteration, and
`[[1,2]] | path(reduce (0,1) as $i (.; .[$i]))` raises in jq as well.

The `tostring` to `not | not` rows are spec 3's share of P6; the `trim`, `ltrim` and `rtrim` rows
came with spec 4's natives (F-70): jq keeps the path when they leave the string unchanged. The
`fromjson`, `toboolean` and `format("text")` rows came with the formats and the two parsing
builtins: jq keeps the path when the result is the input itself, as `fromjson` of the text of
null, `toboolean` of a boolean and `@text` of a string are. In the `foreach … ?//` row only a `foreach … as $name` item keeps its
path (Tracking ITEM, ADR-0048, F-59), so a destructured item is untracked where jq's matcher keeps
one. The last four rows are F-59's, added at spec 3's ticket approval by the grilling-adviser for
the owner under the delegation of 2026-11-14. In the last two rows jq's first matcher step succeeds
on the tracked input and the engine's raises: jq names its second step, and under `?//` the engine runs the next
alternative, which gives another path. That is the only row where relaxing the rule later would
change a result.

Reason: jq decides these by value identity, which the engine's views and identity-free numbers do not
have. jq's own test files contain no such case. Relaxing the rule later only turns errors into
results, except in the `?//` row above.

A `foreach … as $name` item keeps its path only where nothing separates its Var from the bind in the
IR after inlining: no `path()` body, no update lhs, no closure argument of a real call and no lifted
function body (ADR-0048, ADR-0010, issue #298). jq keeps one current path per `path()` run, so it
also accepts the item inside a closure argument or a definition that runs under the run that bound
it, where the engine raises:

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `path-item/deviation-closure-argument` (`deviation item-apart`) | `[[5],[6]] \| def r(g): g, (select(false)\|r(g)); [path(foreach .[] as $x (0;1; r($x)))]` | `[[0],[1]]` | error |
| `path-item/deviation-lifted-capture` (`deviation item-apart`) | `[[5],[6]] \| [path(foreach .[] as $x (0;1; def r: $x, (select(false)\|r); r))]` | `[[0],[1]]` | error |

Reason: a path counts only under the `path()` or update run that made it, and the compiler decides
that from the IR, at no cost at run time. A callee may run the same closure under a `path()` of its
own, where jq raises (`def r(g): path(g), (select(false)|r(g))` in place of `r` above), and the
compiler cannot tell the two apart. Relaxing the rule later, with a root per `path()` run, only turns
errors into results.

## An update keeps its edit when its left side catches an error (ADR-0048, issue #292)

The left side of `|=` can catch an error of its right side: a `?//` in it runs its next alternative. jq keeps the
update's edit in the state of `_modify`'s `reduce`, which that error leaves broken, so the next path fails with an
error the filter does not name. The engine keeps the edit made so far and goes on with the next alternative:

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `path-update/deviation-altbind-edit` (`deviation edit-kept`) | `{"a":[1],"b":3,"c":5,"d":0} \| (.a as $x ?// $y \| if $x then (.b, .d) else .c end) \|= (if . == 0 then error("e") else 7 end)` | error "Paths must be specified as an array" | `{"a":[1],"b":7,"c":7,"d":0}` |

Reason: the engine's edit lives outside the run of the left side, so an error the left side catches leaves it
whole (ADR-0048's path-mode contract). jq's own test files contain no such case.

## An update in a path expression gives an untracked result (ADR-0048, issue #292)

In a path expression, `|=` and what is built on it (`op=`, `//=`, `_modify`, `map_values`, `walk` and the others)
give an untracked result, as `=` does. jq's `_modify` ends by indexing its `reduce` state, the updated input beside
the delete list, and in a path expression that index is a step on an untracked value. So jq raises at the update,
naming that state, even when nothing after it uses the result as a path. The engine raises "Invalid path expression
with result …" only where the result is used as a path:

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `path-update/deviation-modify-in-path` (`deviation modify-untracked`) | `{"a":5} \| try path(.a \|= 1) catch .` | `"Invalid path expression near attempt to access element 0 of [{\"a\":1},[]]"` | `"Invalid path expression with result {\"a\":1}"` |
| `path-update/deviation-modify-in-path-unused` (`deviation modify-untracked`) | `{"a":5} \| try [path((.a \|= 1) \| empty)] catch .` | `"Invalid path expression near attempt to access element 0 of [{\"a\":1},[]]"` | `[]` |

Reason: the engine's Update has no `reduce` state to index. Its edit holds the input and the delete list outside
the run, and the path-mode contract makes an Update's result untracked (ADR-0048). jq's own test files contain no
such case.

## A break is not an error (ADR-0008, issue #7)

In jq, `break $l` raises the error `{"__jq":n}`, where `n` is a per-process label counter. A `try`,
a `?` or a `?//` around it can catch it. In the engine a break is a stop signal and no catch set holds it:

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `control/deviation-try-break` (`deviation break-not-error`) | `[label $f \| 1, (try (break $f) catch .), 2]` | `[1,{"__jq":0},2]` | `[1]` |
| `control/deviation-postfix-break` (`deviation break-not-error`) | `[label $f \| 1, (break $f)?, 2]` | `[1,2]` | `[1]` |
| `control/deviation-altbind-break` (`deviation break-not-error`) | `[label $l \| [[1]] \| .[] as [$a] ?// $a \| $a, break $l]` | `[1,[1]]` | `[1]` |
| `control/deviation-forged-break` (`deviation break-not-error`) | `[label $f \| 1, error({"__jq":0}), 2]` | `[1]` (a forged error breaks) | error `{"__jq":0}` |
| none yet | `label $a \| label $b \| try (break $b) catch .`, inputs `1`, `2` | `{"__jq":1}`, `{"__jq":3}` | nothing |

Reason: `first`, `limit` and `isempty` keep at most one result even when their argument contains a
`?//`, and an embedded Workspace cannot reproduce a counter that grows across inputs. jq's own test
files contain no break under `try`, `?` or `?//`.

## `last/1` has no path variant (ADR-0009, issue #7)

| filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- |
| `[1] \| path(last(.))` | `[]` | error |

Reason: jq bytecodes `last/1` and tracks its one path; the engine makes it a native, and a jq-text
definition would differ the same way. `[1,2] | path(last(.[]))` raises in both.

## Order inside a comparison cycle (ADR-0012, issue #9)

jq compares two literals as exact decimals and every other pair as doubles. So two literals with
the same double, plus a computed number equal to both, form a cycle. Inside such a cycle, the result
of `sort`, `sort_by`, `unique`, `unique_by` and `group_by` is the engine's own; `unique` and `group_by`
can also group differently (`[(1e20+0),100000000000000000001,100000000000000000000] | unique` →
`[1e+20]` on jq). `min`, `max` and their `_by` forms match jq. jq's order comes from libc `qsort`,
The engine's from its own bottom-up merge sort (#73: runs of 1, 2, 4, … merged pairwise). Outside a cycle
the two agree, NaN pairs included: jq-ref keeps a NaN pair in input order because its `qsort` takes
the left entry there, which a different libc need not do; the engine's merge sort keeps it by rule:

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `sort/deviation-cycle-sort` (`deviation comparison-cycle`) | `[100000000000000000001,(1e20+0),100000000000000000000] \| sort` | the input unchanged | `[100000000000000000000,100000000000000000001,1e+20]` |
| `sort/deviation-cycle-unique` (`deviation comparison-cycle`) | `[100000000000000000001,(1e20+0),100000000000000000000] \| unique` | `[100000000000000000001,100000000000000000000]` | `[100000000000000000000,100000000000000000001]` |
| `sort/deviation-cycle-group-by` (`deviation comparison-cycle`) | `[100000000000000000001,(1e20+0),100000000000000000000] \| group_by(.)` | `[[100000000000000000001,1e+20],[100000000000000000000]]` | `[[100000000000000000000],[100000000000000000001,1e+20]]` |

`sort/cycle-min-max` and `sort/cycle-unique-one-run` (the `[1e+20]` example) match jq.

Reason: `==` and `<` stay identical to jq's. A total order would change
`(100000000000000000001+0) == 100000000000000000001` from true to false, and imitating `qsort` would
tie the engine to one binary.

## Size limits of the tape (ADR-0002)

The engine raises a jq error beyond these limits:
- 2^31−3 bytes per document (F-12);
- 2^28−1 bytes per string, quotes included (F-21);
- 2^24−1 bytes per number literal (jq allows up to 999 999 999 digits);
- 2^28−1 entries per container.

jq's limits are higher and of another kind: an array index up to 2^29−1 ("Array index too large"),
strings under 2 GiB, tokens up to 1 GiB, literals up to 999 999 999 characters, and no
per-document limit. Reason: one `long` per value, as recorded in ADR-0002.

## Streaming, when a host enables it (ADR-0007, ADR-0054, issue #6)

Streaming is off by default; in that mode the engine behaves like jq. When a host enables streaming for an
eligible filter (`<fixed path> | .[] | rest`):

- **Results before a late error are kept**: results are emitted before a later syntax error is
  seen. jq prints none.
- **Duplicate keys**: a duplicate of a key on the streamed path is not seen. On
  `{"items":[1],"items":[2]}`, jq gives `2`.
- **Nothing is read after a stop**: when the sink stops, `stream` returns and reads no further, so
  a syntax error later in the document is not seen. jq reads the whole document first (on
  `{"items":[1,2,3],"z":tru}`, `.items[]` gives a parse error and no result, F-4). Its `test:`
  row comes with spec 5b's streaming ticket.

A target that is no array, or a missing path, is read whole and run (ADR-0054), so no row above
applies to it.

## A raw NUL byte outside a string is an error (ADR-0015, issue #11)

| case | filter | input | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- | --- |
| none yet | `-c .` | `1\x002` | `1` | nothing printed, "Invalid character" at the NUL, rc 5 |
| none yet | `-c .` | `[1\x00x,2]` | `[1,2]` | error at the NUL |
| `json/n_multidigit_number_then_00` (`deviation nul`) | `-c .` | JSONTestSuite `n_multidigit_number_then_00.json` (`123\x00`) | `123`, rc 0 | empty stdout, `jq: parse error: Invalid character at line 1, column 4`, rc 5 |
| none yet | `try fromjson catch .` | `"1\u0000]"` | `"Unmatched ']' at line 1, column 3 (while parsing '1')"` (jq-ref 1.8.2) | "Invalid character" at the NUL; the text also ends `(while parsing '1')` |

Reason: bytes would hide behind a NUL in a host's message. jq's master makes one change to
`classify`: NUL is class INVALID, and nothing else differs. jq 1.8.2's `scan` already holds
`case INVALID: return "Invalid character"`, unreached; master's `classify` reaches it (source
read, not run). The engine follows master: the pending token's value is dropped as for `1]`, and the text
is "Invalid character". The row can go once the reference moves past 1.8.2. The replay ticket's
oracle cases pin line and column.

## Regex limit by time, not by retries (ADR-0017, issue #13)

jq stops a match after Oniguruma's retry limit with the catchable error "Regex failure:
retry-limit-in-match over" (`("a"*24+"b") | test("^(a+)+$")`). joni has no retry counter, so the engine
raises the same error when one joni search call exceeds `regexMatchTime` (1 s; a global scan makes
one call per match, ADR-0053). The cut-off depends on the machine, so some patterns succeed in the engine
where jq errors, and the reverse.

## Regex dialect (ADR-0053, spec 4)

The engine runs regexes on joni 2.2.9 with `CAPTURE_GROUP` and a syntax made of `Syntax.PerlNG` and
the operators of Oniguruma's Perl_NT, jq's syntax, that joni reads the same way: the possessive
repeats, the conditionals, `\R`, `\X` and `\K`. jq-ref runs them on its builtin Oniguruma. The
cases `regex/*` record one case per construct of Oniguruma's syntax list and one per compile-error
text. Each construct or text where joni differs is a row here; `jq/oracle/src/test/resources/diff/regex.cases`
gives each case's engine output.

| case | filter | input | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- | --- |
| `regex/absent-repeater` (`deviation regex-absent-group`), `regex/absent-expression`, `regex/absent-stopper`, `regex/absent-range-clear` | `[match("a(?~45)")]` | `"a123b456"` | the match `a123b` | `Regex failure: undefined group option` |
| `regex/anchor-text-segment-boundary` (`deviation regex-text-segment-anchor`), `regex/anchor-text-segment-not-boundary` | `[match("\\y"; "g")]` | `"éx"` | three empty matches | `[]`: `\y` matches the letter y |
| `regex/type-not-newline` (`deviation regex-escape-as-letter`), `regex/type-true-anychar`, `regex/char-octal-codepoint`, `regex/codepoint-sequence-octal`, `regex/error-octal-too-long` | `[match("\\N"; "g")]` | `"a\nb"` | `a` and `b` | `[]`: `\N`, `\O` and `\o` match the letter |
| `regex/codepoint-sequence-hex` (`deviation regex-codepoint-sequence`) | `[match("\\x{41 42}")]` | `"xABx"` | the match `AB` | `[]` |
| `regex/backref-k-relative-forward` (`deviation regex-relative-forward-backref`) | `[match("(?:\\k<+1>\|(a))+")]` | `"aa"` | the match `aa` | `Regex failure: undefined name <+1> reference` |
| `regex/callout-contents` (`deviation regex-callout`), `regex/callout-name`, `regex/error-invalid-callout-pattern`, `regex/error-invalid-callout-tag`, `regex/error-undefined-callout-name` | `[match("a(*FAIL)\|b")]` | `"ab"` | the match `b` | `Regex failure: target of repeat operator is not specified` |
| `regex/if-condition-expression` (`deviation regex-condition-expression`) | `[match("(?(?=a)ab\|cd)")]` | `"ab cd"` | `Regex failure: target of repeat operator is not specified` | `Regex failure: unmatched close parenthesis` |
| `regex/error-invalid-property` (`deviation regex-property-name-text`) | `[match("\\p{Foo}")]` | `"abc"` | `Regex failure: invalid character property name {Foo}` | `Regex failure: invalid character property name <Foo>` |
| `regex/error-too-long-wide-char` (`deviation regex-wide-char-text`) | `[match("\\x{FFFFFFFFF}")]` | `"abc"` | `Regex failure: too long wide-char value` | `Regex failure: too big wide-char value` |
| `regex/error-repeat-target-invalid` (`deviation regex-repeated-lookaround`) | `[match("(?=a)*")]` | `"abc"` | `Regex failure: target of repeat operator is invalid` | one empty match |
| `regex/zero-width-loop-backref` (`deviation regex-backref-in-empty-loop`) | `[match("(?:\\1a\|())*"; "g")]` | `"a"` | two empty matches | the match `a`, then an empty one |

Reason: joni is the JVM's port of Oniguruma (ADR-0017), and a patched joni would be a fork outside
the mutation floors. `builtins-regex-v1` draws only constructs the matrix shows identical.

## Recursion depth on the command line (ADR-0017, issue #13)

jq-ref 1.8.2 completes 10⁷ levels of `def f: if .==0 then 0 else (.-1|f)+1 end; N | f`: N up to
10⁷ prints N, rc 0; at 2·10⁷ and 10⁸ it prints `jq: error: cannot allocate memory`, rc 134 (F-87).
The engine's command line keeps the recursion-depth budget (4 194 304 live activations, at least 10⁶
levels) and ends deeper recursion with a termination: it flushes the results so far, writes
`jq: error: Recursion-depth budget exceeded` to stderr and exits 5 (#107, #197). Reason: recursion
depth bounded by memory, ADR-0011.

## Parse depth (ADR-0017, issue #81)

jq's parser stops when its Bison stack is full (YYMAXDEPTH, 10 000 states) with `memory exhausted`, rc 3. The engine's
stops at 512 nesting levels, with jq's `memory exhausted` block at the token that opens level 513, rc 3. Both
sides are recorded on 1.8.2; the engine's boundary is pinned by jq-core ParseDepthTest:

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `depth/paren-9994` (`deviation parse-depth`) | 9994 parentheses around `1` | `1` | rc 3, `memory exhausted` at column 129 |
| `depth/paren-9995` (`deviation parse-depth`) | 9995 parentheses | rc 3, `memory exhausted` at column 9997 | rc 3, column 129 |
| `depth/array-9994` (`deviation parse-depth`) | 9994 brackets around `1` | the nested arrays | rc 3, column 129 |
| `depth/array-9995` (`deviation parse-depth`) | 9995 brackets | rc 3, column 9997 | rc 3, column 129 |
| `depth/object-3331` (`deviation parse-depth`) | 3331 objects `{"a": …}` around `1` | the nested objects | rc 3, column 641 |
| `depth/object-3332` (`deviation parse-depth`) | 3332 objects | rc 3, column 16658 | rc 3, column 641 |
| `depth/pipe-10000` (`deviation parse-depth`) | `1\|1\|…\|1`, 10 000 pipes | rc 3, column 9997 | rc 3, column 1021 |

The engine accepts 127 parentheses, brackets or objects and 509 pipes, `-` or `try`. Reason: the engine's parser is recursive
descent (ADR-0032), so its depth is Java stack, and the engine starts no thread (ADR-0017). 9994 parentheses need
about 20 MB of stack; 512 levels fit a 512 KiB stack (ADR-0017's `stackBytes`) with about a third to spare.

## Huge constant keys (ADR-0035, issue #65)

jq folds a computed object key whole at parse time, so a key that folds to an array or an object is its compile
error, rc 3, however much the fold builds. The engine folds each node of a filter at most once, and every fold of one
compile, the key checks and the literals a fold builds included, shares one budget of 1 MiB of bytes built and 2^20
steps (ADR-0035, bd34167, 31aca88). A key the budget does not hold is left to the run, which raises the same text
with rc 5 when it reaches the key, and gives the filter's other outputs, rc 0, when it never does. When another key
of the same filter already failed its check, the compile still fails with rc 3, one error short. Both sides are
recorded on 1.8.2. The bound's value is pinned by the edge pair `constant-key-cap/check-edge-under` (1048540 bytes
built, rc 3 as in jq) and `constant-key-cap/check-edge-over` (1048589 bytes, 13 past the bound, the first row below);
jq-core HugeConstantKeyTest pins that a compile past the bound allocates no gigabyte, and the compile budget's bytes,
steps and literal charges:

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `constant-key-cap/check-edge-over` (`deviation huge-constant-keys`) | `{(("x"*21395)/"x"):1}` | rc 3, `Cannot use array (["","","","","","","","",...]) as object key` at column 3 | rc 5, the same text at run time |
| `constant-key-cap/huge-split` (`deviation huge-constant-keys`) | `{(("x"*2000000)/"x"):1}` | rc 3, the same text | rc 5, the same text at run time |
| `constant-key-cap/check-whole-fold` (`deviation huge-constant-keys`) | `{([("x"*1000000),("x"*1000000)]):1}` | rc 3, `Cannot use array (["xxxxxxxxxxxxxxxxxxxxxxx...]) as object key` | rc 5, the same text at run time |
| `constant-key-cap/check-after-the-compile-budget` (`deviation huge-constant-keys`) | `{(("x"*21394)/"x"):1},{(("x"*5000)/"x"):1}` | rc 3, `Cannot use array` at columns 3 and 25, `jq: 2 compile errors` | rc 3, the error at column 3 only, `jq: 1 compile error` |
| `constant-key-cap/unreached-huge-key` (`deviation huge-constant-keys`) | `1, (empty \| {(("x"*2000000)/"x"):1})` | rc 3, `Cannot use array (["","","","","","","","",...]) as object key` at column 15 | rc 0, `1` |

Reason: an untrusted filter such as `{(("x"*1e9)/"x"):1}` would otherwise make the compile allocate gigabytes, where
no budget applies (ADR-0035). A key below the bound keeps jq's rc 3 (`constant-key-cap/split`).

## `$JQ_BUILD_CONFIGURATION` (ADR-0017, issue #13)

jq prints its configure string; the engine prints its own build string.

Spec 7 round 1 fixes the engine's string, proposed by the grilling-adviser for the owner under the
delegation of 2026-11-14 (table in "`-h`, `-V` and `--build-configuration` print the engine's own
text" below).

## Syntax-error text (ADR-0020, issue #15)

| filter | jq 1.8.2 (stderr) | Rail8 jq |
| --- | --- | --- |
| `. as [] \| null` | `jq: error: syntax error, unexpected ']', expecting BINDING or '[' or '{' at <top-level>, line 1, column 7:` … `jq: 1 compile error`, rc 3 | The engine's own syntax-error text, rc 3 |

Reason: jq's syntax-error text comes from Bison's LALR tables (expecting lists that depend on the
parser state, several errors after recovery); the engine's Pratt parser (founding §3) writes its own. A
case whose recording says `syntax error` compares rc and stdout only.

The engine's syntax block is jq's with its expecting list cut (ADR-0032). Its lexical blocks and the
blocks of the two recovery productions it builds match jq's exactly: `'.' error` and `'.' IDENT
error` (`try .["field"] instead of .field for unusually named fields`), and `error ':' DictExpr`
(`May need parentheses around object key expression`). Where jq recovers by a production the engine does
not build yet, the engine stops, and jq's blocks after that point are missing. These are the messages
`Possibly unterminated 'if' statement` (`if . then 1`), `Possibly unterminated 'try' statement`
(`try 1 catch ]`), `break requires a label to break to` (`break 1`) and an object pattern's `May
need parentheses around object key expression` (`. as {1+2: $x} | 1`). They are also the silent
`'(' error ')'`, `'[' error ']'`, `Term '[' error ']'` and `'{' error '}'`, after which jq goes on
and reports later errors (`(1 2) | 3 | 4 5`). The engine's blocks are then a prefix of jq's.
ParserEdgesTest pins the engine's blocks for each example.

## `-h`, `-V` and `--build-configuration` print the engine's own text (ADR-0023, issue #17)

| flag | jq 1.8.2 | Rail8 jq |
| --- | --- | --- |
| `-h` / `--help` | jq's usage text | The engine's usage text (written by spec 7) |
| `-V` / `--version` | `jq-1.8.2` | The engine's version (written by spec 7) |
| `--build-configuration` | jq's build string, as `$JQ_BUILD_CONFIGURATION` | The engine's build string |

Reason: these flags describe the program, not a filter's result; the engine is not jq. jq's rc-2 usage
lines (`jq: Unknown option …`, `Use jq --help for help with command-line options,`) stay
byte-identical. shtest's cases for these flags become deviation cases.

Spec 7 round 1 fixes the texts, proposed by the grilling-adviser for the owner under the
delegation of 2026-11-14 (`docs/wayfinder/spec-7-grilling.md`, question 10). jq-ref 1.8.2
observed; the engine intended:

| case | flag | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| none yet | `-V` / `--version` | `jq-1.8.2` | `rail8-jq-<version>` |
| none yet | `--build-configuration`, `$JQ_BUILD_CONFIGURATION` | `--host=x86_64-linux-gnu --disable-docs --with-oniguruma=builtin --enable-static --enable-all-static 'CFLAGS=-O2 -pthread -fstack-protector-all' host_alias=x86_64-linux-gnu CC=x86_64-linux-gnu-gcc LDFLAGS=-s CPP=x86_64-linux-gnu-cpp` | `engine <version> release 25 interpreter` |
| none yet | `-h` / `--help` | jq's usage text, rc 0 | The engine's own text in `main.c`'s layout with `--explain` added, written fresh, rc 0 |

The build string holds build-time facts only: a runtime Java version would make one filter print
differently per JVM.

## `--explain` is an engine-only flag (ADR-0016, #108)

| case | flag | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| none yet | `--explain <filter>` | `jq: Unknown option --explain` and jq's two usage lines, rc 2 | the filter's `JqFilter.explain()` text, no input read, rc 0 |

Reason: the flag shows how the engine compiled a filter, which jq has no equivalent of (ADR-0016, ADR-0018).
jq's column was observed on jq-ref 1.8.2 (2026-11-15, with and without input). jq-cli's
`MainExplainTest` pins the engine's column against the API's text. No oracle case pins the row: its
`engine-stdout` would hold the whole `explain()` text, which is unstable and which no test pins
(spec 2b, "What a good test checks"). A filter that does not compile ends with jq's compile error
and rc 3, as without the flag.

## Long comma chains (ADR-0034, issue #63)

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| `depth/comma-10922` (`deviation long-comma-chains`) | `1,1,…,1`, 10 922 commas, on `null` | rc 3, `jq: error: function compiled to 65536 bytes which is too long` | the 10 923 ones, rc 0 |
| jq-core `InlineCapTest`, `InlineCostKindsTest` | `def f: .; f,f,…`, 65 537 calls, on `null` | rc 3, `jq: error: function compiled to 524294 bytes which is too long` | 65 537 nulls, rc 0 |

jq-ref compiles 10 921 commas (`depth/comma-10921`, matched) and rejects one more with its own bytecode limit: a
function's code must fit 65 536 bytes. The engine compiles to an IR and an interpreter tree with no such limit, and a long
chain is bounded at run time by the step budget instead (one tick per right branch, F-32; jq-core
CommaChainTest pins chains of 10⁴ and 10⁵). A chain of calls whose expansions would pass the inline cap makes the call
that would pass it a PLAIN Call (ADR-0040 "Amendment (ticket #114)"), so it runs too; jq-ref 1.8.2 rejects the
`InlineCostKindsTest` chains one call past the most that are inlined with the same limit (observed 2026-11-15, -nc -f):
524294 bytes for the one-node bodies, 174766 for the three-node ones and 104862 for the five-node ones.

## Long path chains (F-42, F-44, issue #70)

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| jq-core `LongPathChainTest` | `.a.a…`, 10⁵ steps of `.a`, on `null` | rc 3, `jq: error: function compiled to 300002 bytes which is too long` | `null`, on a 512 KiB stack |
| jq-core `LongPathChainTest` | `.[0][0]…`, 10⁵ steps of `[0]`, on `null` | rc 3, the same message | `null`, on a 512 KiB stack |

jq-ref 1.8.2 (observed 2026-11-13, the filter read with `-f`) prints `null` for 21 844 steps of `.a` and for 21 844
of `[0]`, and rejects one more of either with the bytecode limit of "Long comma chains". The engine lowers a postfix chain
by a loop and pipes a chain of more than 64 nodes balanced (`Resolver.PIPE_CHAIN`); a run of more than 512 steps of
one result or none (field reads, constant indexes and constant slices) becomes one step that takes them in turn
(F-44). Its cost in ticks is the nested chain's. `LongPathChainTest` pins 10⁵ steps of each of `.a`, `[0]`, `["k"]`,
`[1:2]`, `[0]??`, `[]?` and `[]` on a 512 KiB stack (ADR-0017's `stackBytes`), 21 844 and 10⁵ steps of `.a` on the
test thread, and the ticks of the fused and balanced chains. ResolverTest pins that 10⁵ indexes by a variable,
`[$k]`, are piped balanced, 19 levels deep. A step whose key or bounds are computed, such as `[.a]`, `[.a:]` or
`."a\(.b)"`, binds them around the chain before it, so such a chain is as deep as it is long ("IR depth").

## Long definition runs (F-44, issue #70)

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| jq-core `LongDefRunTest` | `def f0: 0; …; def f9992: 9992; [f0, f9992]`, 9 993 definitions, on `null` | rc 3, `jq: error: memory exhausted at <top-level>, line 1, column 167660` | `[0,9992]`, rc 0 |
| `over-cap/flat-4097` (`deviation live-definitions`), jq-core `InlineDepthTest` | `def f1: .+1; def f2: f1; …; f4097`, on `null` | rc 3, `jq: error: too many function parameters or local function definitions (max 4095)` | `1`, rc 0 |

jq-ref 1.8.2 (observed 2026-11-13, the filter read with `-f`) prints `[0,9991]` for 9 992 such definitions and
rejects one more, rc 3. The engine compiles past that count: `LongDefRunTest` pins 9 993 and 10⁵ definitions compiling
and running on a 512 KiB stack. jq-ref counts only live definitions, because it drops unreferenced ones. The engine has no
limit: past 511 nested expansions, a call is PLAIN (ADR-0040 "Amendment (ticket #114)").

## Long operator runs (ADR-0043, issue #94)

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| jq-core `OperatorChainTest` | `.a // .a // …`, 20 000 terms, on `null` | rc 3, `jq: error: memory exhausted at <top-level>, line 1, column 29989` | `null`, rc 0 |
| jq-core `OperatorChainTest` | `.a+.a+…`, 20 000 terms, on `null` | rc 3, `jq: error: function compiled to 199995 bytes which is too long` | `null`, rc 0 |
| jq-core `OperatorChainTest` | `.a and .a and …`, 20 000 terms, on `null` | rc 3, `jq: error: function compiled to 399985 bytes which is too long` | `false`, rc 0 |
| jq-core `OperatorChainTest` | `.a or .a or …`, 20 000 terms, on `null` | rc 3, the same message | `false`, rc 0 |
| jq-core `OperatorChainTest` | `.a == .a and .a == .a and …`, 20 000 terms, on `null` | rc 3, `jq: error: function compiled to 599985 bytes which is too long` | `true`, rc 0 |
| jq-core `OperatorChainTest` | `def f: length + length + …`, 40 000 terms; `f`, on `null` | no result within `timeout 10` | `0`, rc 0 |
| jq-core `OperatorChainTest` | `def f: [(length+length+length), …]`, 15 000 chains, then 13 000; `f`, on `null` | rc 3, `jq: error: function compiled to 405012 bytes which is too long`, and 351012 bytes for 13 000 | the array of 15 000 zeros, rc 0, f lifted; 13 000 compile with f inlined |

jq-ref 1.8.2 (observed 2026-11-13, the filter read with `-nc -f`) runs 6 554 terms of `.a+` (6 553 after
`{"a":1} |`, as `IrDepthTest` writes them), 3 277 of `.a and` or `.a or`, 2 185 of `.a == .a and` and 2 185 of `.a //`, and
rejects one more with the bytecode limit of "Long comma chains", rc 3; 20 000 terms of `.a //`, which nests to the
right, fill its Bison stack first ("Parse depth"). The engine compiles to an IR with no such limit, so an operator run past
jq's limits runs, as a long comma chain does. A run of one arithmetic or comparison operator whose nested form has
more than `Resolver.BIND_RUN` = 64 Binds is one Binds, and a run of more than 64 terms of `and`, `or` or `//` is joined
balanced, about 2·log₂ n levels deep (ADR-0043); the parser reads a run of `//` by a loop, so it takes no nesting level
per term. Each run ticks as its nested form does (jq-core `WideConstructStepsTest`). `IrDepthTest` pins each run at
jq-ref's limit on a 512 KiB stack in a fresh JVM under three JIT tiers, and `OperatorChainTest` 20 000 terms on a
512 KiB stack and 200 000 of each operator but `//` on a 16 MiB one.

## IR depth (F-44, ADR-0040, issue #70)

| case | filter | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- |
| jq-core `IrDepthTest` | `.[.a:][.a:]…`, 2 000 steps, on `null` | `null`, rc 0 | a Stub |
| jq-core `IrDepthTest` | `.[.a][.a]…`, 10 000 steps, on `null` | rc 5, `jq: error (at <unknown>): Cannot index null with null (null)` | a Stub |
| jq-core `IrDepthTest` | `.a+.a-.a+…`, 400 terms, the operators alternating, on `null` | rc 5, `jq: error (at <unknown>): null (null) and null (null) cannot be subtracted` | a Stub |

jq-ref 1.8.2 (observed 2026-11-13, the filter read with `-f`) compiles every row and gives its result. The engine stubs a
filter of more than `Resolver.MAX_IR_DEPTH` = 512 levels of built IR, the leaf counted. A call is not stubbed: one
whose expansion would pass the bound, or would be the 512th nested expansion, is a PLAIN call (ADR-0040 "Inline cap"
and "Amendment (ticket #114)"), so the rows left are constructs other than calls. The depth is the whole IR's, measured once the lowering is done and wherever the
Resolver built a node (ADR-0040 "What counts"): an Ast's own node, the Bind of each value parameter around an
expansion's body, the Bind of a computed key or bound around the chain before it, and the Pipe trees of a chain. So
the bound stubs a construct whose IR is as deep as it is wide, up to `Resolver.BIND_RUN` = 64 nested Binds: an
operator between two filters binds both, two levels a term, and one between variables; `and`, `or` and `//` are a
level a term up to 64 terms; an object's computed value is a level and its computed key two; an interpolation, a
pattern's variable and a value parameter are a level each. Past it none stacks (ADR-0043): an object, an
interpolation, a pattern (`?//` alternatives among them), a value parameter's expansion (#93) and a run of one
arithmetic or comparison operator (#94) lower to one Binds, a level whatever its width, its values in the nested
form's order, and a run of `and`, `or` or `//` is joined balanced, about 2·log₂ n levels ("Long operator runs").
`BIND_RUN` counts Binds, not parts: a part passed as it is, a Const, a Var or an Identity, takes none. `IrDepthTest`
runs each construct at 600 parts on a 16 MiB stack and at jq-ref 1.8.2's widest (4 997 computed values, 4 998 keys
without values, 4 995 computed keys, 4 368 interpolations, 9 361 variables or keys of a pattern, two alternatives of
3 276 variables, 4 095 value parameters, and the operator runs of "Long operator runs"; one more is rc 3 there) on a
512 KiB stack in a fresh JVM, each with jq-ref's result. Nested constructs still stack: a construct under the bound
is its nested Binds, and one past it a level or two (its Binds, then the value it sits in), so nested wide objects
take a few levels each; so do nested definitions and nested value parameters, until a call of them is PLAIN, and a chain that
alternates operators, such as `.a+.a-.a+…`, which is runs of one operator each (ResolverTest, IrDepthTest). The
Binder and the Resolver walk an operator chain by a loop (#86, #94), so a chain of any length past the bound is this
Stub, not a StackOverflowError (jq-core `OperatorChainTest`: 20 000 alternating terms on a 512 KiB stack in a fresh
JVM, 200 000 on a 16 MiB one). The parser's 512 nesting levels bound one body ("Parse
depth"); definitions nest one body in another, so without the bound the IR, and the Resolver's recursion over it,
would be as deep as the inline cap lets them. `IrDepthTest` pins 512 levels, 513, 30 001 levels and the 500 nested
expansions running (jq-ref's results, the deeper ones through PLAIN calls, #114) on a 512 KiB stack in a fresh JVM at
three tiers, and every row above a Stub on a 16 MiB stack.

## Array length limit (ADR-0035, issue #64)

jq 1.8.2 raises "Array index too large" when an array grows past an index of 2^29−1, as `jv_array_append` does
when it collects one more result (`jv_array_set`, src/jv.c:1020). The engine ends a collection that would pass
`Integer.MAX_VALUE − 8` elements with exit 5 and "Bytes-built budget exceeded". It does so even when the bytes-built
budget is unlimited, as on the command line. Reason: a JVM array holds no more elements than that. Also, a collector
charges each element to the bytes-built budget before storing it (ADR-0035), so a collection that large exhausts any
real budget first. A termination of its own would add a public cause for a case no run can reach. query-core's tests
of `CollectOp.grown` pin the engine's side.

## libm last digits (ADR-0051, spec 4)

The computed math builtins print the engine's own last digits, the same on every platform:
`StrictMath` for `acos`, `asin`, `atan`, `atan2`, `cbrt`, `cos`, `cosh`, `exp`, `expm1`, `hypot`,
`log`, `log10`, `log1p`, `pow`, `sin`, `sinh`, `tan` and `tanh` (`pow` gives C's 1 for a base of 1
whatever the exponent and for a base of -1 with an infinite exponent, where Java gives NaN, and
`pow`, `atan2`, `hypot` and `log1p` pass on the NaN jq-ref passes on, so every sign matches);
definitions over `StrictMath` for `acosh`, `asinh`, `atanh`, `exp2`, `exp10` and `log2`; Arm's
optimized-routines for `erf`; FreeBSD's msun, fdlibm's code, for `erfc`, `gamma`, `lgamma`,
`lgamma_r`, `j0`, `j1`, `jn`, `y0`, `y1` and `yn`, and the BSD libm's code for `tgamma`. jq-ref's
digits are glibc's on its CPU and change with the CPU's features (F-65).
Each function's row gives its bound: the largest distance in ulp between jq's digits and the
engine's over its recorded sample, `math-sample/<name>`, and its edges, `math-computed/<name>-edges`.
A case whose digits differ pins the row; a case whose digits agree is an ordinary differential case.
`gamma`, `lgamma` and `lgamma_r` differ most near the zeros of lgamma below 0, where glibc computes
otherwise than fdlibm, and `tgamma` below -170, where its value nears the smallest normal double.

| case | filter | input | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- | --- |
| `math-sample/acos` (`deviation libm-digits`) | `0.125\|acos` | `null` | `1.4454684956268313` | `1.445468495626831`; at most 1 ulp |
| `math-sample/acosh` (`deviation libm-digits`) | `2.625\|acosh` | `null` | `1.6197962748565` | `1.6197962748564998`; at most 1 ulp |
| `math-sample/asin` (`deviation libm-digits`) | `0.3359375\|asin` | `null` | `0.34260039885596516` | `0.3426003988559651`; at most 1 ulp |
| `math-sample/asinh` (`deviation libm-digits`) | `21.5\|asinh` | `null` | `3.7617405103524564` | `3.761740510352456`; at most 1 ulp |
| `math-sample/atan` (`deviation libm-digits`) | `0.375\|atan` | `null` | `0.35877067027057225` | `0.3587706702705722`; at most 1 ulp |
| `math-sample/atan2` (`deviation libm-digits`), `math-computed/atan2-edges` (`deviation libm-digits`) | `atan2(0.25; 1.25)` | `null` | `0.19739555984988075` | `0.19739555984988078`; at most 1 ulp |
| `math-sample/atanh` | `0.5\|atanh` | `null` | `0.5493061443340548` | `0.5493061443340548`; at most 0 ulp |
| `math-sample/cbrt` (`deviation libm-digits`), `math-computed/cbrt-edges` (`deviation libm-digits`) | `27\|cbrt` | `null` | `3.0000000000000004` | `3`; at most 2 ulp |
| `math-sample/cos` (`deviation libm-digits`) | `0.875\|cos` | `null` | `0.6409968581633251` | `0.6409968581633252`; at most 1 ulp |
| `math-sample/cosh` (`deviation libm-digits`), `math-computed/cosh-edges` (`deviation libm-digits`) | `1\|cosh` | `null` | `1.5430806348152437` | `1.543080634815244`; at most 1 ulp |
| `math-sample/erf` (`deviation libm-digits`) | `0.125\|erf` | `null` | `0.1403162048013338` | `0.14031620480133383`; at most 1 ulp |
| `math-sample/erfc` (`deviation libm-digits`), `math-computed/erfc-edges` (`deviation libm-digits`) | `1.09375\|erfc` | `null` | `0.12191242484819001` | `0.12191242484818998`; at most 2 ulp |
| `math-sample/exp` (`deviation libm-digits`), `math-computed/exp-edges` (`deviation libm-digits`) | `1\|exp` | `null` | `2.718281828459045` | `2.7182818284590455`; at most 1 ulp |
| `math-sample/exp10` (`deviation libm-digits`) | `0.1875\|exp10` | `null` | `1.539926526059492` | `1.5399265260594919`; at most 1 ulp |
| `math-sample/exp2` (`deviation libm-digits`), `math-computed/exp2-edges` (`deviation libm-digits`) | `0.625\|exp2` | `null` | `1.5422108254079407` | `1.542210825407941`; at most 1 ulp |
| `math-sample/expm1` (`deviation libm-digits`) | `18.375\|expm1` | `null` | `95534690.37891196` | `95534690.37891197`; at most 1 ulp |
| `math-sample/gamma` (`deviation libm-digits`) | `-2.75\|gamma` | `null` | `0.004487897535955774` | `0.004487897535955854`; at most 92 ulp |
| `math-sample/hypot` (`deviation libm-digits`) | `hypot(0.3333333333333333; 0.7142857142857143)` | `null` | `0.7882354932022309` | `0.788235493202231`; at most 1 ulp |
| `math-sample/j0` (`deviation libm-digits`) | `-2.375\|j0` | `null` | `0.015578373462073285` | `0.015578373462073278`; at most 4 ulp |
| `math-sample/j1` (`deviation libm-digits`) | `-16.25\|j1` | `null` | `-0.043287237340532074` | `-0.04328723734053209`; at most 2 ulp |
| `math-sample/jn` (`deviation libm-digits`) | `jn(3; 6)` | `null` | `0.11476838482077528` | `0.1147683848207754`; at most 8 ulp |
| `math-sample/lgamma` (`deviation libm-digits`) | `-2.75\|lgamma` | `null` | `0.004487897535955774` | `0.004487897535955854`; at most 92 ulp |
| `math-sample/lgamma_r` (`deviation libm-digits`) | `-2.75\|lgamma_r` | `null` | `[0.004487897535955774,-1]` | `[0.004487897535955854,-1]`; at most 92 ulp |
| `math-sample/log` (`deviation libm-digits`) | `0.8125\|log` | `null` | `-0.2076393647782445` | `-0.20763936477824452`; at most 1 ulp |
| `math-sample/log10` (`deviation libm-digits`) | `0.8125\|log10` | `null` | `-0.090176630349088` | `-0.09017663034908802`; at most 1 ulp |
| `math-sample/log1p` | `0.5\|log1p` | `null` | `0.4054651081081644` | `0.4054651081081644`; at most 0 ulp |
| `math-sample/log2` (`deviation libm-digits`) | `0.625\|log2` | `null` | `-0.6780719051126377` | `-0.6780719051126376`; at most 1 ulp |
| `math-sample/pow` (`deviation libm-digits`) | `pow(0.25; 1.3333333333333333)` | `null` | `0.15749013123685915` | `0.15749013123685918`; at most 1 ulp |
| `math-sample/sin` (`deviation libm-digits`) | `1.0625\|sin` | `null` | `0.8735749351670711` | `0.8735749351670712`; at most 1 ulp |
| `math-sample/sinh` (`deviation libm-digits`) | `18.375\|sinh` | `null` | `47767345.68945597` | `47767345.68945598`; at most 1 ulp |
| `math-sample/tan` (`deviation libm-digits`) | `1.875\|tan` | `null` | `-3.185238919501229` | `-3.1852389195012294`; at most 1 ulp |
| `math-sample/tanh` | `0.5\|tanh` | `null` | `0.46211715726000974` | `0.46211715726000974`; at most 0 ulp |
| `math-sample/tgamma` (`deviation libm-digits`) | `-170.5\|tgamma` | `null` | `-3.312739521538607e-308` | `-3.312739521538751e-308`; at most 292 ulp |
| `math-sample/y0` (`deviation libm-digits`), `math-computed/y0-edges` (`deviation libm-digits`) | `0.875\|y0` | `null` | `-0.016508230225285095` | `-0.01650823022528511`; at most 4 ulp |
| `math-sample/y1` (`deviation libm-digits`) | `11.375\|y1` | `null` | `0.08635892725888997` | `0.08635892725889001`; at most 3 ulp |
| `math-sample/yn` (`deviation libm-digits`), `math-computed/yn-edges` (`deviation libm-digits`) | `yn(7; 2.5)` | `null` | `-62.82985596724005` | `-62.82985596724002`; at most 4 ulp |
| `test:` `LibmBoundTest` | each function above over its sample and its edges | — | glibc's digits | exactly at its row's bound |

Reason: only jq-ref's own build on its own CPU gives jq-ref's digits. `Math`'s digits are not fixed
across platforms, and glibc's code is LGPL. jq.test rounds every transcendental it checks
(lines 847–857).

## Zone abbreviations (ADR-0052, spec 4)

`%Z` prints the JDK's English short name for the zone at that instant, `±hh[mm]` where the JDK
has only `GMT±hh:mm`, and `LMT` before the zone's first change of offset. Offsets and daylight
saving time come from the JDK's tzdb (F-66). jq-ref prints tzdata's abbreviation from the system's
zoneinfo. They differ in these ways:
- eras whose tzdata abbreviation the JDK lacks: war and peace time (`EWT`, `EPT`), mean times after
  the first era (`DMT`, `MMT`, `SMT`), Newfoundland's `NST` eras, Moscow's summer `MSD`, London's
  double summer `BDST`, Casablanca's `+00` and `+01` against `WET` and `WEST`, London's 1968-71
  `BST` against `GMT`, Lord Howe's `AEST` before 1981, Apia's second `LMT`;
- zones whose daylight saving time tzdata and the JDK set on opposite sides: Dublin, whose winter
  tzdata calls the daylight saving time (negative saving), and Singapore's 1933-35 offsets. The
  name, and `strftime`'s `%s`, which asks for standard time, differ;
- a `TZ` that is no IANA zone id (a POSIX rule such as `JST-9`, an unknown id, an empty `TZ`): the
  engine runs it as UTC named `UTC`; glibc applies the POSIX rule, or names UTC after the id, or
  `Universal`. A `TZ` with a leading `:` and an unset `TZ` behave as in jq-ref;
- a repeated local time: `mktime` and `strflocaltime` take the offset the previous local conversion
  found, and the engine starts each run afresh, as if from UTC, where jq-ref keeps glibc's state
  for the whole process. One run of the command line sees no difference;
- the tzdata version: the JDK's tzdb (2026e on JDK 25.0.5) against jq-ref's zoneinfo, for offsets
  as well as names.

| case | filter | input | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- | --- |
| `dates/deviation-zone-name` (`deviation zone-names`), `dates/deviation-zone-name-mean-time` (`deviation zone-names`) | `-c '.[] \| strflocaltime("%c %Z %z")'`, `TZ=America/New_York` | `[-850647725]` | `"Sun Jan 17 08:57:55 1943 EWT -0400"` | `"Sun Jan 17 08:57:55 1943 EDT -0400"` |
| `dates/deviation-dst-sign` (`deviation zone-dst-sign`) | `-c '.[] \| strftime("%s")'`, `TZ=Europe/Dublin` | `[0]` | `"-3600"` | `"0"` |
| `dates/deviation-tz-posix` (`deviation tz-not-iana`), `dates/deviation-tz-unknown` (`deviation tz-not-iana`), `dates/deviation-tz-empty` (`deviation tz-not-iana`) | `-c '.[] \| strflocaltime("%Z %z")'`, `TZ=JST-9`, `TZ=Nowhere/Land`, or an empty `TZ` with `TZDIR=/nonexistent` (no zone file to name Universal) | `[0]` | `"JST +0900"` | `"UTC +0000"` |
| `DatesTest.aRepeatedLocalTimeTakesTheOffsetTheRunsPreviousConversionFound` | `strflocaltime("%Z %s")` of `[2021,10,7,1,30,0,0,0]`, `TZ=America/New_York`, in a second run | — | the offset the process found last | `EDT 1636263000`, as in the first run |

Reason: the JDK supplies offsets and English names, not tzdata's abbreviations (F-66). A TZif name
reader would be a second zone source and can come later without rework (ADR-0052).

## `modulemeta` on a module that does not parse (ADR-0017, F-81, spec 7)

Proposed by the grilling-adviser for the owner under the delegation of 2026-11-14
(`docs/wayfinder/spec-7-grilling.md`, question 4). jq-ref 1.8.2 observed; the engine intended:

| case | filter | input | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- | --- |
| none yet | `-L lib -nc modulemeta`, `lib/body.jq` holding `def x: 1; x` | `"body"` | stderr `jq: error: jq: error: library should only have function definitions, not a main expression`; stdout `null`, rc 0 | stdout `null`, stderr empty, rc 0 |

A module with a syntax error behaves alike, but its case would compare rc and stdout only
(ADR-0020).

jq's block is not catchable: `try` does not see it. Reason: the engine writes to no stream of its
own (ADR-0017), and a compile-error block in the middle of a run has no channel in the host SPI.

## `$ENV` key order on the command line (ADR-0017, spec 7)

Proposed by the grilling-adviser for the owner under the delegation of 2026-11-14
(`docs/wayfinder/spec-7-grilling.md`, question 6). jq-ref 1.8.2 observed; the engine intended:

| case | filter | environment | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- | --- |
| none yet | `-nc '$ENV \| keys_unsorted'` | exactly `B=2 A=1` (`env -i`) | `["B","A"]` (`environ`'s order) | `["A","B"]` |

`env` gives the same object. Reason: the launcher passes `System.getenv()`, whose map has no
order, so jq-cli sorts the environment by key. Differential cases print `$ENV.X`, `env.X` or
`keys` only.

## The jq origin on the command line (ADR-0013, ADR-0020, F-81, spec 7)

Proposed by the grilling-adviser for the owner under the delegation of 2026-11-14
(`docs/wayfinder/spec-7-grilling.md`, question 4). jq-ref 1.8.2 observed; the engine intended:

| case | how the program is started | jq 1.8.2 `get_jq_origin` | Rail8 jq |
| --- | --- | --- | --- |
| none yet | by its bare name, found on `PATH` | `"."` | the directory `PATH` found the launcher in |

Started by its full path, as `./rail8-jq` or as `bin/rail8-jq`, the engine gives what jq gives: the launcher passes
`$(dirname "$0")` unchanged. A script found on `PATH` gets its found path as `$0`, where a binary
gets its bare name. jq's origin is `dirname(argv[0])`; the engine's is `Invocation.origin`, which the
launcher sets to `$(dirname "$0")`. Reason: a shell launcher cannot see the bare name it was
called by, and the found path keeps `$ORIGIN/../lib/jq` beside the program, not the caller.
Differential cases print only `type` or a suffix of an origin.

## `module not found` with `HOME` unset (ADR-0017, F-81, spec 7)

Proposed by the grilling-adviser for the owner under the delegation of 2026-11-14
(`docs/wayfinder/spec-7-grilling.md`, "Ticket approval (2026-11-14)"). jq-ref 1.8.2 observed; the engine
intended:

| case | filter | environment | jq 1.8.2 | Rail8 jq |
| --- | --- | --- | --- | --- |
| none yet | `-n 'import "q" as q; .'` | no `HOME` | `jq: error: module not found: q (Could not expand ~/.jq. (Could not find home directory.))`, rc 3 | `jq: error: module not found: q`, rc 3 |

Reason: the loader SPI gives no reason for a miss (F-81), and a reason channel would widen the
public SPI for one environment. The recorder always sets `HOME`, so the row is pinned by a `test:`
method.
