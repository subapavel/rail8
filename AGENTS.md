# Rail8 — rules for agents

Rules for every agent in this repository (Claude Code, Codex, any other). Rail8 is an open-source
integration platform whose goal is "find anything, fast": what it stores about messages is set for
each flow, and it has no replay. Java 25, Vert.x 5.1, PostgreSQL, ClickHouse, Valkey, S3; Apache 2.0.
`docs/ARCHITECTURE.md` describes what the code does today and what is planned: read the parts your
change touches. Everything in the repository is in English, except the UI's translations in `ui/locales/`.

## How to work

- Think first. State your assumptions; when a requirement is unclear, ask before you code.
- Simplicity: the least code that solves the task. No speculative features, options or layers.
- Surgical changes: touch only what the task needs; leave unrelated code, comments and style alone.
- No decision is final. When the task can be built only by patching around an earlier decision,
  design or contract, stop: tell your parent which one forces the patch and what changing it would
  mean, so the owner can reopen it. A reopened decision keeps throughput and latency at least as good.
- Verifiable goals: turn the task into a test that fails first, then make it pass. Before the review,
  break the code each new test covers (delete a line, flip a condition), see that test go red, restore
  the code, and name each break in the pull request.
- Comments and docs are for people: what the code does, its inputs, its outputs. Each one stands on
  its own, with no task ids, decision ids or pointers to other files.
- UI: a screen follows `docs/UI-PATTERNS.md` (Ant Design 6 and its tokens, ProComponents v3,
  React Flow for graphical editors). Look up each component and pattern with the antd tools (skill
  `antd`, its MCP server) before writing it. A pull request that adds or changes a screen carries
  its pictures in both themes, and the session has looked at them. Pictures are never committed to `main`: the pull
  request links them on a branch `pictures-<its branch>` of one commit, which the session pushes; workflows write the
  branch `pictures` over after the merge and delete `pictures-<its branch>` when the pull request closes,
  and a daily sweep deletes any left behind.
- UI browser tests: a click into a dialog, menu, list or confirmation comes after `await opened(...)` of
  that element (`ui/src/motion-test.ts`); while it opens its content moves, and a click can be lost.
  A flaky test gets its cause fixed, never a longer wait.
- Contracts first: a new contract (an adapter, a step, the API for custom code, plugin loading) is
  `class:C` work, designed and agreed before the implementation (skill `design-it-twice`).
- Unsure? Ask the owner-proxy: open a GitHub issue labelled `owner-question` (agent `owner-proxy`).
- Library APIs: Context7 first, then `javap` on the resolved jar. Never an API from memory.

## One task

1. One task = one GitHub issue = one fresh session, branched from `main`.
2. The session writes the test and the code. Before it merges, it runs `ci/check` for every row the
   paths of its change match: the commands the workflows run (`ci/check help`). The pull request lists
   each command with its result, or why it could not run; a run counts only when it was seen to reach
   its end.

   | The change touches | Before the merge | On `main` after it |
   | --- | --- | --- |
   | any path | `ci/check guard` | |
   | `platform/`, `examples/`, `bench/`, a `pom.xml`, `.mvn/`, `.java-version` | `ci/check platform <modules>` (the modules it touched, as `-pl` names them) | `ci` |
   | `ui/`, `.nvmrc`, `mapping/contract/` | `ci/check ui` | `ui-ci` |
   | the UI's server (`ui/server/`, `ui/src/**/server/`, `ui/vite.config.ts`), the admin API (`platform/runtime/**/admin/`), `ui/e2e/`, `mapping/corpus/` | `ci/check ui-stack quickstart adapter-kit` | `ui-ci`, `ci` |
   | `docs/QUICKSTART.md`, `docs/ADAPTERS.md`, `HANDOVER.md`, a compose file, `deploy/`, `bin/`, `examples/`, `platform/cli/`, how the node starts (`platform/node/`, `platform/runtime/**/Main.java`) | `ci/check quickstart adapter-kit stack` | `ci` |
   | `mapping/` | `ci/check mapping` | `mapping-ci` |
   | `jq/` | `ci/check jq` | `jq-ci`, `jq-nightly` |
   | `xslt/`, `platform/steps/xslt/` | `ci/check xslt` | `xslt-ci` |
   | a file a test or script reads (`git grep -l <its name>`) | the area of that test | its workflow |
   | `ci/check`, `.github/workflows/` | every area the change alters | their workflows |
3. It opens a pull request. Every commit is signed off (`git commit -s`, checked by DCO).
4. One review by a different agent (`reviewer`), launched at the effort the class sets: correct behaviour, needless complexity, readable
   comments. Wording in docs is never a reason to send a change back. One round of fixes.
5. Its own build green and the sign-off check green, then the session merges the pull request with the
   rebase method. It does not wait for other checks on GitHub.
6. After the merge, it starts each workflow of the table's last column on `main` (GitHub tool
   `actions_run_trigger`: `run_workflow`, ref `main`), removes `in-progress`, sends its parent the
   merge commit and the workflows it started, and ends. It does not wait for them: the control
   session reads their results, and a red one becomes an issue labelled `priority`.

The dispatcher (`.claude/routines/dispatcher.md`) picks the tasks and starts their sessions; a
session removes the label `in-progress` from its issue once its pull request is merged.

Design first only for `class:C` work (skill `design-it-twice`). A hard design is narrow: one
contract, with everything else it touches in one closing list, "designed later". The owner-proxy
judges the design and a second model argues against its text in at most two rounds; when the second
round leaves only concrete findings with a clear fix and does not attack the core, the design is
agreed by taking them in, and when it attacks the core the session stops and its parent asks the
owner. A `class:C` issue takes two sessions: the first designs, writes the agreed contract into the
issue, labels it `design-agreed` and stops; the second builds from that contract and opens the pull
request, which the second model then reviews. No records beyond the issue, the pull request and the
commits.

## Task class

Every task issue carries one class label (an `owner-question` issue carries none). It sets the model and effort of the session and the review:

| Label | Work | Session | Review | Design first |
| --- | --- | --- | --- | --- |
| `class:A` mechanical | docs, CI scripts, fixtures, mock behaviour, compose files | Sonnet 5.5, medium | Opus 5.5, medium | no |
| `class:B` standard | a component with its mock or a step behind an agreed contract, a fix in existing code, the admin API, the CLI | Opus 5.5, high | Opus 5.5, high | no |
| `class:C` hard | a new contract, public types in `rail8-api`, JSON Schemas, storage format, security, batcher, admission, `BlobStore`, concurrency, leases | design: Opus 5.5, high (label `security`: Fable 5.2, xhigh; label `storage`: Fable 5.2, high); build: Opus 5.5, high | Opus 5.5, high | yes, `design-it-twice` |

A `class:C` issue whose design is one of security carries the label `security`; one whose design
sets a storage format carries `storage`. The highest effort is the default nowhere else: a session
asks its parent for it, and the owner agrees, when a design has not moved after two rounds of review.

Whoever opens the issue sets the class; when it is unclear, the owner-proxy decides. When a task
turns out harder than its class, raise the label and say why in the issue. Never lower it mid-task.

Blocking on every change: the sign-off check on GitHub, and the session's own build with unit and
integration tests on one Postgres version. The build runs Error Prone (its errors fail);
`ci/change_guard.py` rejects task or decision references in comments and hard-coded colours on the
changed lines. Once a day, before the owner's morning overview, GitHub builds `main`, runs the tests
and starts the platform in Docker; when that is red, its fix is the first task of the day. Coverage,
mutation tests, a second Postgres, Windows and performance are switched off for now.

## Technical rules

- `Envelope` is an immutable record; every step returns a new one.
- `Body` is one final class over a `BlobStore`: `open()` gives a fresh stream every time. Never a
  consumable stream or a byte array as the domain type.
- `Step` is `Envelope apply(Envelope)`, `Stage` is `Envelope apply(Envelope, Pipeline rest)`. Both
  run on the message's virtual thread and may block through Vert.x clients and `Future.await()`.
  Verticles own sockets and timers and never run a pipeline.
- Dependencies point `api` ← `core` ← `runtime`, enforced by ArchUnit. Components and steps depend
  on `api` only; only `runtime` talks to Postgres, S3, Valkey or ClickHouse.
- All contact with the systems a flow talks to goes through the Component SPI; the platform's own
  stores (Postgres, S3, Valkey, ClickHouse) are not part of that. Every component ships with a
  mock that passes the same contract suite as the real one.
- State whose loss loses messages lives in Postgres, never in a cache.
- Clock, timers and ids are injected. Tests use a fake clock, never sleep.
- Sizes are `long`. Every limit is finite.
- Dependency licences: Apache 2.0, MIT, BSD, MPL 2.0, EPL only, and OFL 1.1 for fonts the UI bundles, whose licence
  files stay as their packages ship them. SAP JCo is `provided` scope.
- The W3C test suites (XML conformance, QT3 for XPath, XSLT 3.0, XSD) are test inputs, not dependencies, and their
  W3C licences are allowed for that one use: a test run downloads each at a pinned commit; none is copied into the
  repository, modified or shipped.
- Unicode data the XSLT engine keeps as a table of its own (the names of the Unicode blocks) is under the Unicode
  licence (Unicode-3.0), allowed for that one use; its licence notice stays next to the table.
- A speed gate is read on a noisy runner like this: each row against its baseline in the same run, with
  several forks; three runs interleaved; a row fails when its median misses the bound in all three runs, and
  a run that meets the bound is noise. The pull request gives the ranges. A gate is never lowered and never
  read more softly: when one fails, the same pull request builds the speed, or its numbers go to the parent.
- Never weaken or skip a test to go green; never put a secret in the repository.
- A security weakness goes to the parent session by message, and to no issue, pull request, commit
  or comment until its fix is merged; the fix's own text names what it changes, never the attack.

<!-- antd-cli setup start -->
## Ant Design CLI Skill

Use the shared Ant Design skill at `.agents/skills/antd/SKILL.md` before working on Ant Design code in this repository.

The skill teaches agents when and how to call `@ant-design/cli` commands such as `antd info`, `antd doc`, `antd demo`, `antd token`, `antd semantic`, and `antd changelog`.

<!-- antd-cli setup end -->
