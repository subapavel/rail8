# Rail8 Mapping

Open-source mapping engine and editor for enterprise integration. Draw a mapping between two
message structures the way SAP PO graphical mappings work — queues, contexts, standard functions —
and run it on Java 25. A drawn mapping exports to XSLT 3.0. Java UDFs, a bytecode tier and a
stylesheet front end are planned. The editor is React + Ant Design.

Imported from `github.com/subapavel/flottila-mapping` with its history on 2026-11-15 (D-150). `#N` in a
commit, an ADR or a finding of the mapping means that repository's issue or pull request; `F-n` up to F-53
in a mapping document means `docs/findings/F-n.md` here; the root's series continues at F-54 (D-151).

Status: the engine and the studio work end to end for XML output.

Built:
- Structures from XSD, WSDL and JSON Schema (2020-12), with errors that give file, line and column.
- A mapping saved as one JSON file (`formatVersion` 1), compiled to a tree of executable nodes and
  run by an interpreter; the standard functions and the node functions of SAP PO (queues, contexts,
  `SUPPRESS`), as listed in `contract/function-catalogue.json`. A JSON Schema can be a source; a
  mapping whose target is JSON is refused at design time (`json-target-unsupported`).
- XML output, and an export of a mapping to XSLT 3.0 (`engine/xslt-export`), checked against Saxon on
  the corpus. The studio has no endpoint for the export yet.
- The embedding API (`engine/embed`) and the `mapping` step of a flow that uses it
  (`../platform/steps/mapping`).
- The studio's services (`studio/`: catalogue, canonical form, create, structure, compile, test with
  the display queue, refresh) and the studio screens in the Rail8 UI (`../ui/src/mapping/`).
- The corpus (`corpus/`): 251 mappings and 361 cases, 149 of them observed on PO and CPI, and the
  JMH benchmarks of `bench/`.

Not built yet:
- JSON output, and so a JSON target.
- The importer of SAP PO and CPI mappings, and `formatVersion` 2.
- The bytecode tier.
- The XSLT and XPath front ends: a stylesheet does not run on the engine.
- User-defined functions (`engine/udf` and `engine/udf-api` hold only a module descriptor), lookups,
  parameters, headers, properties, attachments and several source or target messages. They wait for
  the platform's data model.

See `docs/GATE.md` for the checks of milestone 1 and `docs/wayfinder/phase-0-map.md`.

Built AI-first: agents write the code under the repository's process (the root `AGENTS.md`) and the engine's technical rules in `CLAUDE.md` here; work is tracked in
GitHub Issues.

## Run the Mapping studio and test a mapping

1. Start the node and the UI as the repository's `docs/QUICKSTART.md` does. The UI's development server reads the
   mappings of its working folder (`RAIL8_WORKSPACE`), where the quickstart makes `corpus/` the package
   `mapping-corpus`, and the node runs the engine.
2. Open http://localhost:5173 and choose **Mappings** in the navigation. It lists the mappings.
3. Choose **Open in studio** on a mapping, for example `order-id-copy`. It opens read-only.
4. Choose **Edit**, then the **Test** tab.
5. Paste the mapping's corpus input into the Source pane, for example
   `corpus/cases/link/direct-copy/001/input.xml` for `order-id-copy`.
6. Choose **Run simulation**. The Result pane shows the output, and the processing log shows the run.

http://localhost:5173/e2e/fake/ runs the Mappings screen on a built-in fake service, with no backend.

Licence: Apache 2.0 (the root `LICENSE`). Third-party notices: the root `NOTICE`.
