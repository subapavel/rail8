# Hand-over

This file tells you how to start the Mapping studio, draw and run a mapping, and run the gates
and benchmarks. It covers GATE check 9. You need only JDK 25, Node 22 (22.19 or newer,
`../ui/package.json`) and Docker with Compose v2. The studio is part of the Rail8 UI, the repository's `ui/`.

## Start the stack on Linux

Start from a clean clone. The commands below run in the repository's root, as `../docs/QUICKSTART.md` runs them. The
Maven wrapper `./mvnw` downloads Maven; you install nothing else.

An installed Maven (`mvn`) within the enforcer's range (3.9.11 up to, not including, 4) works the
same: replace `./mvnw` with `mvn` in any command below.

### Development: the node and the UI

The Rail8 UI's development server answers the studio's `/api` over its working folder, a directory of
`*.mapping.json` files and the schemas they read (`RAIL8_WORKSPACE`), and calls the node's mapping module, which runs
the engine. The node runs in Docker with its admin API published on `127.0.0.1:8081` only. Build and start it:

```bash
./mvnw -B -ntp -q clean package -DskipTests -pl :rail8-node,:rail8-cli -am
export RAIL8_ADMIN_TOKEN=$(bin/rail8 key new)
[ -s ~/.rail8-secrets-key ] || { t=$(mktemp ~/.rail8-secrets-key.XXXXXX) && openssl rand -base64 32 > "$t" && ln "$t" ~/.rail8-secrets-key; rm -f "$t"; }
export RAIL8_SECRETS_KEY=$(cat ~/.rail8-secrets-key)   # the secret store's key, made once and kept (docs/QUICKSTART.md)
docker compose up -d --build
until curl -sf localhost:8081/health >/dev/null; do sleep 2; done
bin/rail8 bootstrap --admin owner --deploy-account deploy --token-file ~/.rail8-deploy-token   # prints owner's password, once
```

Copy the corpus into the working folder once, as the package `mapping-corpus` in a git repository of its own, and start
the UI in the same terminal. Vite serves on port 5173:

```bash
mkdir -p ~/rail8-workspace && cp -r mapping/corpus ~/rail8-workspace/mapping-corpus
(cd ~/rail8-workspace/mapping-corpus && git init -q -b main && echo '* -text' > .gitattributes && git add -A && git commit -qm 'The mapping corpus')
cd ui
npm ci
RAIL8_TOKEN=$(cat ~/.rail8-deploy-token) RAIL8_WORKSPACE=$HOME/rail8-workspace npm run dev
```

The UI runs without a login, as the account `deploy` that `bootstrap` made: its developer role is what the studio's calls
to the node's mapping module need.

To check that the studio's API answers, print the status code of two GETs in another terminal (each gives `200`). The
server answers only its own pages, which a browser marks with the `Sec-Fetch-Site` header; without it the answer is
`403`:

```bash
curl -s -o /dev/null -w '%{http_code}' -H 'Sec-Fetch-Site: same-origin' http://localhost:5173/api/mappings
curl -s -o /dev/null -w '%{http_code}' -H 'Sec-Fetch-Site: same-origin' http://localhost:5173/api/catalogue
```

`/api/structures` takes POST only, so a GET gives `405`. The list answers without the node; the catalogue, and opening,
saving and running a mapping, need it.

Open http://localhost:5173 and choose **Mappings** in the navigation. The corpus' mappings are under
`mapping-corpus/`, such as `mapping-corpus/mappings/order-id-copy`.

http://localhost:5173/e2e/fake/ runs the Mappings screen on a built-in fake service, with no
backend.

## Windows

This section is not verified by the gate. The ticket and spec gates are bash scripts for Linux and the VM.

The stack does not start from Windows PowerShell: run the commands above inside WSL 2, with Docker Desktop's WSL
integration on and the repository cloned inside the WSL file system.

The benchmarks run on Windows for information only. Build `benchmarks.jar` in `mapping/`, then run it:

```powershell
mvn -B -Pbench -pl bench/jmh -am package -DskipTests
```

```powershell
java -jar bench\jmh\target\benchmarks.jar
```

Numbers from a PC judge nothing and write nothing (spec #181).

## Draw and run a mapping in the studio

ADR-0028 describes the studio. The tabs are Overview, Definition, Test, Signature and Functions.
Definition and Test show only a link to Signature until the mapping has both a source and a
target message, so you choose the messages first. The corpus example is `order-id-copy`: it
copies a field of `corpus/structures/skeleton/order.xsd` to the same field of the same schema.

1. Choose **Mappings** in the navigation of the UI. It is a table of the mappings with the
   columns Name, Package, Source, Target and Description. Each mapping opens in a tab of its own.
2. Choose **New mapping**. Enter a Name and, if you like, a Description. The Package is empty, or
   the path of a folder that already exists in the workspace. The studio does not create
   folders: a Package that does not exist gives "no such mapping or directory in the workspace"
   (a 404). Create. The studio opens in edit mode on the **Signature** tab.
3. On the Signature tab, the source side says "No source message yet." Choose **Add source
   message**. The "Choose source message" dialog opens. In **Bundle**, write one schema path per
   line, relative to the mapping's package (the workspace root when the Package is empty). For the
   example: `structures/skeleton/order.xsd`. Leave **Root** as "XML element" and fill **Root
   element** (`Q{urn:rail8:corpus:skeleton}Order`). Choose **Apply**. Do the same with **Add
   target message**.
4. Open the **Definition** tab. Drag a source field onto a target field for a direct connection.
   In the expression of a target field, drag from an output to an input to connect boxes. To add
   a box, choose **Add node** in the canvas toolbar and pick a function.
5. Choose **Save**. It writes the mapping file to the workspace.
6. Open the **Test** tab. Paste a source message into the Source pane, for example
   `corpus/cases/link/direct-copy/001/input.xml`. Choose **Run simulation**. The Result pane shows
   the output. The **Processing log** shows the run.
7. To see a queue, go back to the Definition tab. Right-click a node of the expression (a function
   box or the target field's node), then choose **Display Queue**. Or select the node and choose
   the **Display Queue** button of the canvas toolbar. The dialog shows the queues of the last
   test run. Without a run it says "No test data yet" and, in edit mode, offers **Load test
   file**.

To compare with the finished example, choose **Open in studio** on `order-id-copy` in the list.

## Run the gates and benchmarks

Run the spec gate once per spec, in `mapping/`:

```bash
scripts/gate-spec.sh <spec> [pit-modules]
```

Step 5 of the spec gate runs JMH. It judges the benchmarks, and step 4 writes `ratchet/bench.tsv`,
only on the VM with this label and `nproc` equal to 4. Without the label it measures and prints:

```bash
MACHINE_LABEL=claude-cloud-4vcpu scripts/gate-spec.sh <spec> [pit-modules]
```

A target and a regression are judged on the median of three runs. Baselines come from the spec
gate only (ADR-0021, Notes of 2026-11-11; F-36).

Build and run the benchmarks yourself with `-Pbench`:

```bash
../mvnw -B -Pbench -pl bench/jmh -am package -DskipTests
```

```bash
java -jar bench/jmh/target/benchmarks.jar -f 3 -wi 3 -i 5 -w 1s -r 1s -prof gc
```

The numbers of spec 6 are in `bench/RESULTS.md`: "Spec 6 first measurement (#189)" and "Orders
allocation (#194)". A run off the VM is informative only.

The `mapping-bench` workflow (the root `.github/workflows/mapping-bench.yml`) is a manual smoke test at `-f 1`. It is never
a gate.

Check this file with its script test:

```bash
bash scripts/test/handover-test.sh
```

## Open findings

Findings are in `docs/findings/`. On 53415fbf these are open or deferred (the others are closed,
accepted or decided):

- F-13: the ticket-gate budget is missed once the engine has code; the profiling moved to a
  process spec after milestone 1.
- F-16: the mutation ratchet counts timed-out mutants as killed; deferred to the same process spec.
- F-18: the XSLT export's first-read rule rests on Saxon laziness; closed, the export was removed
  on 14 December 2026.
- F-27, F-28, F-30, F-31, F-32: wording questions for the owner on ADR-0013 and ADR-0027.
- F-38: a mandatory target field reads a context its queue lacks; open, deferred past milestone 1
  (#220). `target/minOccurs/004` stays `assumed`.
- F-51: a constant fed into a context function is written into every Item (ADR-0004:65); open. The
  fix and a corpus case come after milestone 1 (#221).

The observation request #222 is deferred past milestone 1 (F-53); it does not hold the gate.
F-53 point 4 (the re-pin rule in ADR-0026) is the next step after the gate.

## ADRs to revisit

- ADR-0013 and ADR-0027: the amendments that F-27, F-28, F-30, F-31 and F-32 ask for.
- ADR-0004: the observation requests, and line 65 (a constant fed into a context function; F-51).
- ADR-0006: the readability of its amendment list, and the assumed readings that #222 asks about.
- ADR-0026: the re-pin rule, a pinned-71 re-pin also when fidelity or an execution kind changes
  (F-53, point 4).
- ADR-0021: the bytecode tier, and the optional `po-owner-local` and `is-owner-local`
  observation requests (#191). They never gate.
- ADR-0017: the ticket-gate budget (F-13).

## Next three specs

In this order (`docs/GATE.md`, "After milestone 1", grilling #19):

1. JSON output: constructor records, serializer and export (ADR-0008).
2. The bytecode tier: `engine/bytecode` and the fifth metamorphic variant (ADR-0021).
3. `formatVersion` 2 and the PO importer (ADR-0010).

The findings of #212 do not move these three specs.

The XSLT front end follows them. UDFs, lookups, parameters, headers, properties, attachments and
several messages wait for Rail8's data model (ADR-0030).
