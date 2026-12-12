# Rail8

Open-source enterprise integration platform where **monitoring is the product**: every message,
every step and every payload is captured and searchable — and the runtime also
delivers messages reliably and fast. Java 25 · Vert.x 5.1 · PostgreSQL · ClickHouse · Valkey · S3
(Apache Kafka only as an optional add-on, D-134). Apache 2.0.

**Status: under construction, not usable yet.** Tag `proto-m1` is the milestone-1 state (one
module, Vert.x 4.5, the flow `HTTP → validate → extractKey → route → XSLT → HTTP` with snapshots,
DLQ and a Postgres work queue). What is built and what is planned is in
`docs/ARCHITECTURE.md`.

To send a message through a local node now: `docs/QUICKSTART.md` (Docker Compose, the demo package, the admin API).
To write an adapter and run it with the UI: `docs/ADAPTERS.md`.
To serve the UI to the people of an installation: `docs/UI-SERVER.md`.

Where to look:

- `docs/ARCHITECTURE.md` — what the code does today, and what is planned
- `ui/README.md` — developing, theming and testing the web application
- GitHub Issues — the open work
- `AGENTS.md` — how the work is done (one issue, one session, one pull request, one review)
- `docs/DECISIONS.md` — what was decided
- `docs/archive/` — earlier documents: the old architecture, the briefs, findings and reviews
- `agent/cloud/` — the cloud environment the autonomous session runs in

Build at the current state, JDK 25, with the repository's `./mvnw` (Maven 3.9.11) from the root. The repository holds
three areas:

- the platform, `platform/` and `bench/`, built from the root together with the engines its steps depend on (the jq
  step on the engine in `jq/`, the mapping step on the engine in `mapping/`):
  `./mvnw -B -ntp clean verify -Drail8.engines.skipTests` for the unit tests, with `-Pit` to include the Testcontainers tests
  (Docker required); the switch skips the engines' own tests, which their own builds run. Modules:
  `rail8-api`, `-testkit`, `-core`, `-runtime`, `-components/*`, `-steps/*`, `-schemas`, `-cli`,
  `-sim`, `-archtest`, `-bench`.
- the mapping engine, `mapping/` — imported with its history, with its own parent pom, rules and
  decisions (`mapping/README.md`, `mapping/CLAUDE.md`, `mapping/docs/adr/`):
  `./mvnw -B -ntp -f mapping/pom.xml -Pbench clean verify`.
- the web application, `ui/`, with the mapping studio — Node.js 22: `npm ci`, then `npm run dev` to
  run it, `npm run test` and `npm run test:browser` for its tests (Chromium), `npm run e2e` and
  `npm run e2e:stack` for its end-to-end scenarios, `npm run build` for the production build.

On Windows with Python 3 and Docker Desktop using Linux containers, run
`python ci/maven_docker.py -B -ntp verify` from the repository root to verify the current working tree on Linux.
Maven receives the arguments you pass, including module selections such as `-pl :rail8-runtime -am`.
The runner includes tracked and nonignored new files, uses its own Maven cache, and prints the directory under
`target/docker-maven/` containing the test and coverage reports. The `it` profile needs a build environment with
access to a Docker Engine for Testcontainers. This runner keeps the host engine outside the build container.

The milestone-1 prototype survives as tag `proto-m1` and in the history of the files that moved;
the demo flow it ran lives in `examples/demo/` until P0-12 converts it.

Rail8 (R8 for short) is the product's name. Contributions are accepted under the Developer Certificate of
Origin: sign your commits (`git commit -s`).
