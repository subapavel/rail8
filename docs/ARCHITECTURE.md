# Rail8 architecture

Rail8 is an integration platform: it receives messages from one system, works on them and sends them
to another. Its goal is "find anything, fast": every message can be found and followed step by step.
What is stored about a message is set for each flow. Rail8 has no replay: a message is never run again
from its stored history.

This document describes what is in the code today. Each part ends with **Planned**: what the owner
has decided will come and is not built yet. Comparisons with SAP Process Orchestration (PO) and SAP
Integration Suite (CPI) are given where they help.

Stack: Java 25 on virtual threads, Vert.x 5.1, PostgreSQL, a body journal on each node's local disk,
Valkey (optional), and git repositories the packages are deployed from. Licence Apache 2.0.

## 1. Overview and terms

| Term | What it is | Closest SAP term |
| --- | --- | --- |
| **Envelope** | One message as it moves through a flow: id, flow, step number, headers, props, keys, body, attachments. Immutable; every step returns a new one. | the message in the pipeline |
| **Body** | The payload. A handle to bytes in a `BlobStore`; `open()` gives a fresh stream each time, so a body can be read any number of times and is never held as a byte array. | payload / main document |
| **Headers** | Transport metadata as it arrived. Nothing is passed on to a party unless the flow lists it in `forwardHeaders`. | HTTP headers, adapter-specific attributes |
| **Props** | Typed values a flow keeps for itself while it runs (for example the party a `setProp` step chose). Never sent out. | exchange properties in CPI |
| **Keys** | Business keys (an invoice number), set by `extractKey` and indexed for search. Never sent out. | user-defined message search attributes |
| **Step** | `Envelope apply(Envelope)`: one change to a message. | an iFlow step |
| **Stage** | `Envelope apply(Envelope, Pipeline rest)`: a step that decides how often the rest runs (zero, once, many times). Route, filter, split and retry are stages. | router, filter, splitter |
| **Flow** | One file: where messages come from, how they are delivered, and the steps they pass. | iFlow; integrated configuration in PO |
| **Process** | A named block of steps in a flow file, run inside the same message where a `process` step calls it. | Local Process Call in CPI |
| **Endpoint** | One file: a named inbound or outbound connection (scheme, direction, options). **Replaced** by System and Connection (below); the word leaves Rail8 when they are built. | communication channel |
| **Component** | The code for one scheme (`mock`): a consumer for inbound endpoints and a producer for outbound ones. All contact with the outside world goes through a component. | adapter |
| **Package** | A folder of flows, endpoints and their files, deployed together under one name and version. | integration package in CPI; software component version in PO |
| **Node** | One running Rail8 process. Several nodes share one Postgres. | server node of a PO cluster |

**Planned names.** The owner has decided a model that replaces the endpoint (`docs/DECISIONS.md`, D-167 to D-183). Until
it is built, the parts below describe the endpoint files the code reads today. The names, in the UI, the files and the
documents:

| Term | What it is |
| --- | --- |
| **Party** | A company Rail8 exchanges messages with, or one's own, marked **Own company**. A whole profile: basic data, contacts, identifiers, systems, certificates, parameters, agreements. |
| **System** | An application that sends or receives, with a **Name** (logical, in git, the same in every environment) and an **Instance name** (entered in each environment). Its key is party and system, the party optional: `eshop`, `acme/edi`. |
| **Connection** | How Rail8 reaches a system with one adapter: `eshop/rest`, `acme/edi/as2`. Git holds its name, its adapter type and a description; its settings are entered in each environment, or it is switched to a built-in mock. |
| **Credential** | How a system proves itself to Rail8: a name and a password, an API key, a client certificate, an OAuth2 token. Belongs to one system; entered in the environment. |
| **Identifier** | What a party or a system is called inside messages: a type and a value, optionally valid in one named system. |
| **Interface** | The description of an API or a message (OpenAPI, WSDL, OData metadata), a file of the package. |
| **Sender, Receiver** | The two ends of a flow. The sender holds the adapter type, the settings in the flow and who may send; a send step picks its connection by name, computed, or by agreement. |
| **Allowed senders** | Who may send to a flow: Named systems, Subscribers, By agreement. |
| **API product, Subscription** | A set of flows offered to callers as one, composed in the environment; a system's right to call it. |
| **Agreement, Transaction, Agreement template** | What is exchanged with a party and how; one exchange of an agreement, switched on and off on its own; a prepared set of transactions, in git beside the flows it names. |
| **Interchange, Number sequence** | One EDI envelope; a counter for interchange numbers, in Postgres. |
| **Draft, Activate** | A change saved but not yet in force; putting it in force. |
| **Design, Configure, Monitor** | The three parts of the UI: what is in git, what an environment holds, and monitoring. |
| **Connection administrator, Party administrator, Message sender** | The roles of the configuration of an environment and of the entry; the first two exist, the message sender is planned (`docs/USERS-AND-ROLES.md`). |

From the words of SAP PO and SAP Integration Suite to these. Rail8 supports moving from both and is a copy of neither.

| SAP PO and Integration Suite | Rail8 |
| --- | --- |
| Party | Party |
| Business system, business component, communication component | System (its name) |
| The technical name in the SLD, such as `EP1CLNT100` | The system's instance name; Rail8 has no SLD and no renaming at deploy |
| Communication channel (PO) | A connection, whose settings are entered in the environment |
| An adapter configured on an integration flow (Integration Suite) | A system with a connection; the settings in the flow stay in the flow |
| Integration flow, integrated configuration | Flow |
| Trading Partner Management agreement | Agreement, with its transactions |
| API artifact, product, application, subscription | The rules of an API are part of the flow; API product and Subscription are composed in the environment. Whether a caller and an application are one object is open (`docs/DECISIONS.md`, D-174) |
| `SAP_Sender` and `SAP_Receiver`, the sender and receiver searched by party, component and interface | The sender and every receiver on every message |

Every step and stage runs on the message's own virtual thread and may block (wait for a database,
for a party) without holding a platform thread. Vert.x verticles own sockets and timers and never
run a pipeline. Clock, timers and id generation are injected, so tests run on a fake clock.

The modules point one way: `rail8-api` ← `rail8-core` ← `rail8-runtime`, checked by an architecture
test. Components and steps depend on `rail8-api` only; only `rail8-runtime` talks to Postgres, S3 or
Valkey. `rail8-cli` sits on top and may use every module.

## 2. The path of a message

### Delivery modes

A flow sets `delivery.mode`:

| Mode | What the sender gets | When the steps run | On failure | SAP term |
| --- | --- | --- | --- | --- |
| `sync` | the flow's result as the reply (HTTP 200) | on the sender's request, while it waits | the error reaches the sender | Best Effort (BE) |
| `at-least-once` | 202 after the message is saved | later, by a worker | retried, then parked among failed messages | Exactly Once (EO), with a possible second delivery when a node dies |
| `at-most-once` | 202 at once | at once, on its own thread | logged and dropped | — |

### Receiving and saving (`at-least-once`)

1. The component receives the message. The HTTP consumer streams the body into the blob store and
   refuses a body over `limits.maxBodyBytes` with 413.
2. **Admission** checks the flow's budget of messages and bytes in flight (`limits.maxInFlight`,
   `limits.maxInFlightBytes`; by default twice the CPU cores, and that many times the body limit).
   With no room the answer is "try again": HTTP 503 with `Retry-After`. Nothing waits in memory.
3. **Save.** The body is appended to the node's body journal and forced to disk. Then one Postgres
   transaction writes the arrival record, the business keys and a row in the `work` table that points
   at the body in the journal. Saves of many messages are grouped into one transaction (up to 64
   messages, 1 MiB or 1 ms), and several groups may commit at once.
4. **Acknowledge.** Only after the commit does the sender get 202 with the message id in
   `x-message-id`. A save that does not finish within `delivery.saveTimeout` (5 s) answers 503.
   Postgres runs with `synchronous_commit=on`; in a deployed environment it also needs a synchronous
   standby by default (`RAIL8_PG_DURABILITY=ha`).

HTTP answers: 200 a reply, 202 accepted, 400 malformed or refused for good, 413 too large, 422
invalid, 502 or 503 a party failed (503 when worth trying again), 500 anything else.
A failed run's answer carries a fixed text per status ("the message is invalid", "the receiver
cannot be reached now", "the flow failed") and the message's id in `x-message-id`; a body the store
cannot take is 500 "the message could not be stored". The failure's detail goes to the node's log and
to the message's history, never to the caller. Before any adapter gets a request, the node's HTTP
port reads what its caller presented, then removes the headers that carry a caller's proof
(`authorization`, `proxy-authorization`, `x-api-key`, `apikey`, `rail8-sender`,
`rail8-proxy-secret`, `x-forwarded-client-cert`; `HttpIngress.PROOF_HEADERS`) and cuts the UI's
cookies (`rail8-session`, `__Host-rail8-session`, `rail8-device`, `__Host-rail8-device`;
`HttpIngress.PLATFORM_COOKIES`) from its `cookie`, so none of them reaches an envelope, a record or
a forwarded header. A reply's `Set-Cookie` of one of those cookies is never sent; other cookies pass.

### Processing

A **worker** claims the row and runs the steps. Work is found in three ways: the node that saved the
message hands it straight to a free worker on the same node; other nodes get a Postgres `NOTIFY` after
the commit; and every worker also checks the table every 30 s in case a signal was lost. A claim uses
`FOR UPDATE SKIP LOCKED` and takes a 30 s lease that the worker renews. A claim skips the rows that
the node's own workers still hold, so a run whose lease ran out before it answered is not started
again on that node; its late answer still settles the row, and a WARNING names it.

When a worker finishes a message of an ordered flow, one transaction completes it and leases the
key's next message to the same worker, which runs it at once (the same-key fast path). When the
answer to that transaction is lost, the worker sends the same call again. The queue finds the next
message by a tag the first call wrote on it (the finished row's seq and attempt) and answers it again
as the same hand-out, with no attempt counted, so it runs as its first attempt. Until that answer
comes, the node's claims skip the next message, even once its lease ran out.

What stays open: when the call sent again is given up (its window of two leases ends, or the node
closes), or when a claim's answer is lost, the message handed out stays leased to the node unseen. It
is claimed at its lease end with one more attempt counted. With no attempt left (`retries` 0, or an
operator's retry, which allows one more) it is parked as out of attempts without having run, and an
operator's retry recovers it.

**Upgrading to the fast path's tag.** The migration adds the columns `work.taken_after_seq` and
`work.taken_after_attempts`. A node of the earlier version neither writes, clears nor skips the tag,
and that is safe: it takes a row leased to another node only once that node's membership lapsed; the
call sent again finds a row only while it is leased to the node that sends it; a call waiting to be
sent again lives only in the memory of the node's process; and a tag left behind by a downgrade never
matches, because a seq is never used twice. Stop a node's process before an earlier version starts
under the same node id.

### Retry after a failure

There are two levels:

- **Step retry, in place.** A step marked `retryable: true` is retried on the same thread under the
  flow's `retry: {attempts, initial, max, multiplier}` with exponential backoff. Without `retry`
  there is none.
- **Run retry, later.** When the run fails, the work row is put back with a later due time and the
  whole run starts again from the saved arrival. The installation default is 3 retries, 5 minutes
  apart (`RAIL8_RETRIES_COUNT`, `RAIL8_RETRIES_INTERVAL`); a flow overrides it with
  `delivery.retries: {count, interval, multiplier, maxInterval}`. No thread sleeps while it waits.
  Like the retry of a message in error in PO's adapter engine, but automatic.

A fault that cannot get better (malformed or invalid input, a final refusal by the party) is not
retried. Any other fault is, at both levels: an HTTP 404 from the party, too.

A send step may narrow that with `retryOn`, a list of the retry conditions its adapter offers: http
offers `connection` (refused, reset or closed, or an unknown host), `timeout` and `status` with the
codes 100 to 599, such as `retryOn: [{on: connection}, {on: timeout}, {on: status, codes:
"429,500-599"}]`. A fault of the step that met a condition is retried only when the list names the
condition, and for `status` its code; otherwise it is final at both levels, and the message is parked
after its first run. `retryOn: []` retries no such fault. A fault that met no condition keeps the
rules above, and so does every fault of a step without `retryOn`. The node refuses `retryOn` on a
step whose adapter offers no condition (`direct`), names one it does not offer, or names codes outside
its bounds; with `byProp`, every adapter the step may send to must offer each condition. Each adapter
lists its conditions in `GET /admin/components`.

### Failed messages

When the retries run out, the message is **parked**: a row in the `dlq` table refers to the saved
arrival (the body itself stays where it is; a row is only written once that body is durable). This is
the list of failed messages, like messages in error status in PO's message monitor.

- `GET /admin/dlq` lists them.
- `POST /admin/dlq/{id}/retry` runs one once more under the same id, as its last attempt.
- `POST /admin/dlq/{id}/cancel` ends one, with an optional reason (`{"reason": "…"}`, at most 1024
  characters). Its records and bodies stay until retention removes them.
- Each retry and cancel writes an audit row in the same transaction, naming who acted (part 10, Admin
  API), the caller's address and, for a cancel, the reason and the error.
- A message that cannot even be parked is **held**: it stays in `work`, is never claimed again and,
  for an ordered flow, stops its key. An operator lists held items and releases them; a release is
  audited.
- A row whose body was lost with a node's disk can be discarded by an operator; the act is audited.

### A run's time limit, and cancelling a running message

Each run of a message has the flow's `delivery.timeout` (30 s by default, at most 24 h): a sync call
from its admission, an at-most-once run, and each claim of an at-least-once message. When it passes,
the run stops. The step it is in is interrupted, no later step and no new send starts, and a step
retry neither waits nor tries again. A send already started has until the same deadline, when its
producer cuts it, and the run ends only once its sends have settled; a sync or at-most-once run also
ends at the node's stop deadline. A step that returns before it notices the stop keeps its result.

- The history has a failed row at the step where the run stopped: `its time limit of PT30S passed`.
- `at-least-once`: a failed attempt that may get better, so the run retry and the park apply to it as
  to any other failure.
- `sync`: the sender gets 503 with `Retry-After`. `at-most-once`: it is logged and dropped.

`POST /admin/messages/{id}/cancel` cancels an at-least-once message that has not ended. It takes the
same optional reason as the cancel of a failed message and writes one audit row.

- A message that is queued, waiting for its retry or running is marked in its work row, in the
  audit's transaction. The answer is 202 `{"id", "auditId", "cancelledAt", "state": "stopping",
  "node"}`. A run on the node that took the call stops at once. A run on another node, the one
  `node` names, stops at that node's next lease renewal (within 10 s at the default lease). A message
  that is not running stops at its next claim, before its first step does anything; `node` is null
  then. A second cancel answers with the first one's audit row and writes nothing.
- The history of a cancelled message has a failed row at the step where it stopped: `cancelled by
  alice: <reason>`. The message ends: it is never retried or parked, and the next message of its key
  runs once its run and its sends are done.
- A parked message is ended as by `POST /admin/dlq/{id}/cancel`: 200 with `"state": "ended"`.
- A held message, or one whose body was lost: 409. They keep their own release and discard.
- `sync` and `at-most-once` runs are not cancelled; their time limit ends them. Any other id: 404.

A cancel takes longer:

- for a message whose body is in a dead node's journal: it stops when that node comes back;
- for a message behind an older message of its key: it stops when its turn comes;
- for a message without a key whose last attempt fails just as the cancel commits: it can be parked
  all the same, and a second cancel ends it (200, `"state": "ended"`);
- for a step that ignores the interrupt (a long XSLT or jq evaluation): its message, and the key of
  an ordered flow, stays taken until the step returns. Once the run has gone on for its time limit
  plus the lease, a WARNING names the message, the step and the thread.

With `recording: {level: off}` no failed row is written: the audit row and the log show the stop.

**Upgrading to the cancel.** The migration adds the column `work.cancel_audit`. A node of the earlier
version runs a marked message as if it were not cancelled, so upgrade every node before cancelling.

### Delivery in order

A flow with `partitionBy: <key>` processes the messages of one key one at a time, in the order they
were accepted, like EOIO with a queue name in PO. The key comes from a business key the flow extracts.
A row is claimed only when no older row of the same key exists and no other worker holds the key.

- While a message waits for its next retry, its key waits too.
- When the retries run out, the message is parked and **the key's queue stops behind it**, like a
  stopped EOIO queue in PO: its work row stays, and the key's later messages wait in order. Other keys
  go on. The park and the stop are one write, so a crash cannot leave one without the other.
- `GET /admin/work/stopped` lists the stopped keys, each with its message, the error and how many
  messages wait behind it.
- An operator retries the message, which runs again in its place before the messages behind it, or
  cancels it, which lets the key's next message go on. Nothing else ends a stop; a release of held
  items does not.
- A flow file that still sets `onFailure` is refused: there is no choice to make.
- A package that would stop running a flow at-least-once is refused while that flow has items in the
  work queue, a stopped key's included.

### Duplicates

The platform deduplicates nothing: every arrival it accepts is a new message. `sftp` only makes sure
it does not read the same file twice: once a file is delivered it is deleted or moved. A file whose
delete or move failed is delivered again in a later round, and a file uploaded again is processed
again, each as a new message. HTTP has no deduplication either.

When a node dies after sending but before recording the send, the next worker sends again: parties
see a second delivery with the same `x-message-id`, by which they can drop it.

**Upgrading to the stop.** The migration adds the column `work.stopped_at`. While nodes of the
earlier version still run, they keep parking a failed message of an ordered flow and going on with its
key; they list a stopped key among the held items, and Postgres refuses their release of it. A package
cannot be valid for both versions when it has an ordered flow: the earlier version needs `onFailure`
with `partitionBy`, this one refuses it. Upgrade every node, then deploy such packages again without
`onFailure`; until then this version lists them as failed.

**Planned**
- Deduplication only where the flow's author asks for it, by a key the author chooses.
- What happens when a step fails, defined by the flow's author: an error message to a party, a
  chosen answer to the caller, or a few steps of its own (like an exception subprocess in CPI).
- What is left in the code from replay is removed.
- A message is done when it is sent. A party's acknowledgement is a separate fact on it: waiting,
  acknowledged, rejected or overdue. On a rejection or an overdue acknowledgement Rail8 alerts and
  shows the state; it does not send again by itself.
- The sender and every receiver on every message: party (may be empty), system, and the instance
  name as it held then, and what the caller proved itself with. They are written at every recording
  level, `off` included. A call between flows keeps the caller's sender (`docs/WHO-MAY-SEND.md`).
- A number from a number sequence is given to a message once and kept with it; a retry uses the same
  number. The sequence's state is in Postgres.

## 3. Storage

### Postgres

Postgres holds everything whose loss would lose a message, and the message history. A node needs
Postgres 17 or newer: it bounds a transaction of the `inputs` table with `transaction_timeout`.

| Table | Holds |
| --- | --- |
| `work` | messages accepted and not yet done: flow, key, attempt, due time, lease, whether it is held, stops its key or is cancelled, and where the body is in the journal |
| `messages`, `message_keys` | one record per step of each message (outcome, error, times, CPU, headers, props, keys, body hash and size, the lines the step's code logged), indexed by flow, step path and start for the search by step, by the start of each arrival (with its flow and step path) for the list of recent messages, by the start of each failed or retried row for the counts by status, and the business keys for search |
| `message_phrases` | the phrase of a failed step that carries one, beside its row of `messages`: namespace, the adapter's scheme for a component's phrase, code, template, values, references and cause, at most 8 KiB. A batch with no such failure writes nothing here. The timeline and `GET /admin/dlq` carry it as `phrase` beside the English `error`, with one `names` table at the answer's top level for the references it holds |
| `dlq` | parked messages, by reference, each with the phrase of its failure when it carries one |
| `body_refs`, `journal_segments`, `journal_keys`, `journal_nodes`, `journal_losses` | where each durable body is, the journal files, their wrapped encryption keys, and losses an operator accepted |
| `installation` | the name of the installation the database serves, written by the first node that starts over it |
| `nodes` | node membership and leases, and what each node holds of the configuration of the environment: the generation and stamp it read, in which epoch, when, and the objects it left out; only the admin API's answers read those columns |
| `inputs` | the right to receive on an input that runs on one node at a time: one row per place, held by one incarnation of one node under a token from the sequence `input_holdings`, never given twice; a join of the same node id frees the old incarnation's holdings after its lease end, and after such a forced handoff, or a holder released by a peer, the next holder first waits out the old holder's fence on its own monotonic clock. A lasting connection and a legacy polling consumer hold their input here (part 6) |
| `deployments` | which commit of which repository each package runs, its content digest and the pins of its dependencies |
| `node_packages` | what each node of the pool runs, written by that node alone as the epoch it joined with: each package's version, repository, commit, state and why it runs behind; nothing decides by it, and its loss loses no message |
| `audit` | operator acts and the acts on users and sessions, each with who acted, how they proved it and the id of their session |
| `users`, `role_assignments`, `sessions`, `tokens`, `devices`, `token_ceiling`, `login_limits`, `admin_bridge` | the users of the admin API with their roles and who granted each, their sessions, named tokens and browsers' device credentials (by fingerprint), the longest a token lives, the failed logins of each name and device, and whether the shared token still works (part 10) |
| `bodies` | old bodies stored in the database; read only, kept as a fallback |
| `config_store`, `config_objects`, `config_history` | the configuration of the environment (`docs/ENVIRONMENT-CONFIGURATION.md`): each connection's values and each system's instance name, as a draft, the version in force bound under the secret store's key, the secret administrator's consent and a connection's stop, with the history of each object; every node reads it whole at its start, then on each notice on `rail8_config` and every 5 s, and keeps what it read as an immutable snapshot |
| `step_labels` | one document per flow and commit a deploy ran: each step's path with its labels, from the outermost call to the step, each one's name (or null), type and, for a call, the process it calls; and each way of a router with branches under its own path, its labels ending in the way, `{name, way: when \| otherwise}` with the way's condition cut as `when` when it has no name. A row of history reads its step's labels from the document of its flow under the commit it ran with, so it keeps them after the step is renamed or deleted. A deploy writes its flows' documents in the transaction that saves its record and marks the package's other documents retired; a rollback brings an earlier one back as it was written; a restore writes the documents its record's commit lacks, as for a record saved before the table existed, and leaves the others as they are; a deploy of a package that has no commit writes its documents under the empty commit, replacing what they held, and retires the package's other documents under the empty commit, as its undeploy retires them all; a delete retires the package's documents |
| `deployment_connection_uses` | the connections a deployment's flows use, a retiring flow's until its drain ends; empty until a deploy writes them |
| `deployment_systems` | nothing reads or writes it: a system is an object of the environment, never of a package |

Migrations run at node start (Flyway).

A node holds at most `RAIL8_PG_POOL_SIZE` + 6 connections to Postgres, and one more while it deploys or undeploys. The
intake's share (`RAIL8_PG_POOL_INTAKE`, at least 2) holds the at-least-once saves, and the work pool everything else; the two
together make `RAIL8_PG_POOL_SIZE`, at least 3. The intake commits each group in flight on a connection it opens itself (at
most `RAIL8_INTAKE_GROUP_CONCURRENCY`), and a pool of the rest of its share runs its other statements. A commit connection
counts until its session is over, and like a pooled connection it is closed after `RAIL8_PG_IDLE_TIMEOUT` without a byte. A
connection that may still hold a transaction is closed at once and never reused, and its backend is terminated from the
intake's pool (Postgres lets a role end its own sessions); it counts until that backend exited, or the termination
failed or waited 5 s. A save that has no commit connection within
`RAIL8_PG_POOL_WAIT` after its group's window, because every one is busy or still closing, is refused at once.
The admin API checks users and sessions in a pool of two connections of its own, so it lets a deploy or an undeploy in
while the work pool is busy. The counts by status of the list of messages run in a pool of two connections of their own,
so a count never takes a connection from the workers; a third count waits for one as a statement waits on any pool. The membership and the LISTEN connection have one connection each. Check `max_connections`
against the number of nodes before upgrading. Once the LISTEN connection listens, the node reads the secret store and
the configuration again, for any change it was told of before it listened. Its start waits for those two reads before
it restores the packages, so the restore's read does not find the work pool's queue full of the node's own reads.

A pooled connection that reads and writes no byte for `RAIL8_PG_IDLE_TIMEOUT` (default one minute, from 1 ms to one
hour) is closed by the client, in each of the four pools. This bounds a statement whose server went silent, when the
network to Postgres was cut or its host froze: the caller gets a failure, and the pool opens a fresh connection for its
next caller. Sessions still run with `statement_timeout=0`. The bound has two costs. A pooled connection left unused that
long is closed too, and the next caller opens a new one. A caller whose connection is closed during a commit does not know
whether the commit happened. A save whose answer does not come within the save timeout is in the same state today, and the
sender's retry under at-least-once covers it.

The membership, LISTEN and deploy connections are not pooled and have no idle timeout: each is quiet between its calls by
design. Each has a bound of its own, counted on the node's timer:

- The membership connection: a call on it (the join, a renew, a release, the count of the other members) that is not
  answered within half of `RAIL8_NODE_LEASE` (15 s by default) fails and closes the connection; the next call opens
  another. The node lease's own deadline for a renew is the same bound.
- The LISTEN connection: each try to open it and have its `LISTEN` acknowledged that takes longer than
  `RAIL8_PG_IDLE_TIMEOUT` is closed. The node's start fails on the first try, and a reconnect tries again after its
  backoff. A connection that is listening sends nothing, so one that went silent is not noticed; what it would have
  carried is found anyway, by the workers' check every 30 s, the configuration's read every 5 s and the secret store's
  tick.
- The deploy connection, which holds the pool's lock: a step on it (the connect, the lock, a read, a write, the unlock)
  that is not answered within `RAIL8_STOP_DEADLINE` (10 s by default) fails and closes the connection. Closing it frees
  the pool's lock once the server sees the connection gone.

The connect of each of the three counts in its bound, handshake included: a server that accepts the connection and then says
nothing does not keep the attempt, or its socket, open past the bound. An attempt that runs out of it closes its socket.

### The body journal

Bodies do not go into Postgres. Each node writes them to an append-only journal on its local disk:

- Files are segments of records; a sealed segment ends with an index. A body larger than one record
  (256 KiB) gets a segment of its own.
- Every record is encrypted with AES-256-GCM under a key derived from a tenant key, which is stored in
  Postgres wrapped by a master key. The master key comes from a file or an environment variable and
  must be the same on every node of an environment. A node without one does not start.
- One writer thread collects every append waiting at that moment and forces the file once for all of
  them, so many messages share one disk sync.
- At start the journal checks every record by its checksum, cuts an unsealed segment at its first
  bad record and seals it. If a body that the database says is durable is missing, the node refuses
  to start until an operator accepts the loss.
- A sweeper deletes sealed segments that nothing needs any more: no open save, no work row, no
  recent kept body.

Small bodies are first held in memory under a node-wide byte budget (256 MiB) and go to the journal
when they must be durable. Reads look in memory, then the local journal, then in the journal of the
node that holds the body (see part 6).

#### Storage for diagnostic body captures

The trace catalog publishes immutable generations from `trace/` inside the journal directory.
For persistent captures, mount a separate ext4 filesystem of at most 1 GiB there. The delivery
filesystem must also be ext4. On Linux the writer checks that both filesystems lead to directly
attached ATA disks with different hardware world-wide IDs and full provisioning. Device-mapper,
thin volumes, loop devices, unknown device stacks and copy-on-write pools fail this check. A
distinct tmpfs mount of at most 1 GiB can provide independent temporary capacity.

For process-restart tests, a journal that owns an entire base-page Linux tmpfs mount can share it with
preallocated slots. Stop the node and run the provisioning command using the original value of
`RAIL8_JOURNAL_MAX_BYTES`. This example creates four 8192-byte slots for a journal with a
16 MiB maximum.

```sh
java -cp /opt/rail8/rail8-node.jar dev.rail8.runtime.journal.TraceProvision /journal 16777216 4 8192
```

The provisioner holds the journal's exclusive lock. It measures the mount's usable space plus the
actual lengths of the delivery segments and replicas. It reserves twice the original maximum before
allocating optional space, leaving room for the original startup check and concurrent delivery
spills. Slot sizes must be multiples of the filesystem block size. The provisioner writes a nonzero
byte on every page, forces the slots and checks the remaining space again. A writer stages and
publishes a generation within one slot. Expiry returns that slot for reuse after its readers close.
The 64 MiB staging limit charges each shared slot for its full allocated size while a write is in
progress. On independent storage it charges the complete encrypted record rounded to filesystem
blocks. Staging files left by an interrupted write use the same budget until reclaimed.
Once provisioned, these operations allocate zero additional tmpfs data pages. An interruption during
provisioning can leave partially written slots within the admitted allocation. The next trace
reconciliation clears unpublished provisioning files.

Tmpfs survives a process restart while the same mount remains live. Unmounting it or restarting
the host loses its contents. Use persistent storage for delivery and captures that must survive a
host restart.

Before rolling back the last upgraded node, schedule a one-shot expiry worker from the upgraded
image for each journal holder. Run it at the existing retention interval, with the holder's node
configuration, PostgreSQL connection settings, and the same journal and trace mounts. Run one
sweep successfully before stopping the upgraded node and keep the schedule active while the old
binary handles delivery.

```sh
java -cp /opt/rail8/rail8-node.jar dev.rail8.runtime.store.VisitRetention
```

The worker checks the holder's local journal identity against its PostgreSQL registration. Each
successful exit completes one sweep. Retry a failed invocation. Live visits and parked work keep
their entitled generations. The worker unlinks expired files, including abandoned staging, and
leaves delivery's lock, keys and segments to the running node. On a shared tmpfs, unlinking releases
expired slots back to the mount. Provision new slots offline before capturing again if capacity
is needed. Resume the upgraded node's regular expiry worker before removing the rollback schedule.

### Valkey, S3, ClickHouse

- **Valkey** holds only the cache of custom code that the nodes share (part 5). Valkey's own
  eviction stays off (`noeviction`, its default); the cache keeps its own limits. It is optional; a
  node without it warns at start that it keeps the cache in its own memory. Which node receives on an
  input is held in Postgres (part 6), never in Valkey.
- **S3** is not used: packages are deployed from git.
- **ClickHouse** receives a copy of message history, the feed. Postgres stays the record: ClickHouse's
  content is derived and can be rebuilt from Postgres, and nothing on a message's path waits on it.
  Each row of `messages` carries the id of the transaction that wrote it, `tx`, a column default.
  One node at a time ships a stream, under a lease in `feed_streams` timed by the database's clock;
  each round reads whole transactions below the oldest one still open, at most 20,000 rows and 64 MiB,
  and sends them in one HTTP insert (Vert.x's HTTP client, no ClickHouse library) under a token
  ClickHouse deduplicates on, so a range sent again after a crash lands once. A row whose message's
  arrival row is not yet visible waits up to 60 s; one shipped without it counts in `orphans`. A
  failed insert retries the same range after a back-off from 1 s doubling to 60 s. Rows from before
  the feed are shipped once, in key order. A transaction above 64 MiB goes in several inserts, each
  under its own token. When ClickHouse refuses the rows themselves (not a password or a missing table),
  the feed halves the range down to one transaction, or one row of the backfill, and `error` names it;
  `POST /admin/feed/{stream}/skip` drops those rows from ClickHouse's history for good and counts them
  in `dropped`, as retention does with rows it deletes before they ship. The feed keeps the system
  identifier and timeline it ships from. When they change (a promoted standby, a restore to a point in
  time; state `RECOVERING`) it waits until every insert begun before the change has landed, removes
  from ClickHouse the rows above what it had shipped (`alter table … delete`; what it had shipped before
  a rebuild stays, as Postgres may no longer hold it), and ships again from there
  under a new epoch; a newly taken lease also checks that no transaction id in ClickHouse is above what
  the feed knows it shipped. A restore into a new cluster whose transaction ids are behind (state
  `RENUMBERED`) waits for `POST /admin/feed/{stream}/renumber`, which sets the `tx` of every row in
  ClickHouse to 0 and ships every row Postgres holds again; `POST /admin/feed/{stream}/rebuild` ships
  every row again. A reader merges ClickHouse's rows at or below `shipped` with Postgres's rows above
  it only when the stream says that is exact: not during the backfill, a recovery, or with more than 200,000 rows waiting. It is on when
  `RAIL8_CLICKHOUSE_URL` names a server and database (`http://clickhouse:8123/rail8`), with
  `RAIL8_CLICKHOUSE_USER`, `RAIL8_CLICKHOUSE_PASSWORD` and, for https, `RAIL8_CLICKHOUSE_SSL_ROOT_CERT`;
  `RAIL8_FEED_INTERVAL` (200 ms), `RAIL8_FEED_TIMEOUT` (30 s) and `RAIL8_FEED_LAG_WARN` (1 min) tune
  it. A stream that is behind (a full batch waits) ships at most `RAIL8_FEED_CATCH_UP` rows a second
  (10,000), so a backlog after a ClickHouse outage drains beside the messages rather than ahead of
  them; set it above the rows a second the node writes at its peak. It has its own pool of three connections,
  and one more for its two indexes on `messages`, which the holder builds concurrently before it ships:
  `messages_tx` over `tx` and `messages_untxed` over the key of the rows without `tx`. Until
  `messages_tx` is valid the stream ships nothing and its status counts nothing waiting. The node creates the tables in ClickHouse
  (`message_rows`, and the per-message `message_arrivals` and `message_attempts` its views fill) and
  keeps their rows `RAIL8_HISTORY_MAX_AGE` (31 days; never shorter than `RAIL8_RETENTION_MAX_AGE`). `/health` shows each stream under `feed` without turning 503; `GET /admin/feed` shows more.
  Kafka is not used: a flow asking for a Kafka queue is refused.

### Retention

Message history, kept bodies and delivery identities are deleted after 7 days
(`RAIL8_RETENTION_MAX_AGE`), except for messages still in `work` or `dlq`. A failure's phrase goes with its message's
record. Parked messages are never
deleted.

The audit is kept for `RAIL8_AUDIT_MAX_AGE`, from P30D to P3660D, P365D by default; a node whose
value is shorter than `RAIL8_RETENTION_MAX_AGE` does not start, as a message's status reads its cancel
from the audit. The same job deletes the sessions that ended longer ago than that, the tokens that
expired or were revoked longer ago than that, the device credentials that expired longer ago than that, and the login
limit's rows without a failure for 24 hours. It deletes the history of the configuration older than that, except each
object's 100 newest activations while the object is not removed, and the row of an object removed longer ago than that
with no history left. A write keeps an object's history at 1,000 rows, never one of its 100 newest activations.

A retired document of `step_labels` is deleted `RAIL8_RETENTION_MAX_AGE` after it was retired, unless a message of its
flow still in `work` or `dlq` arrived under its commit.

A message can be saved with a body whose key names another message (the caller's body, handed to a
callee). The save keeps that body in the same transaction, and the message's work row points at the
same place in the journal. A body still held only in memory is written to the journal first. A body
already in the journal is referred to there; no bytes are copied. Retention keeps the kept body while
any work row points at that place, so the callee can read the body after the caller is done.

**Planned**
- Message history and payloads move to ClickHouse, off the message's path, kept long and searchable
  including payload content. Each flow sets what is recorded and for how long, with installation
  defaults. The `bodies` table goes away.
- Bodies that wait long (a parked message, a party down for days) move to S3 in the background, so
  a node's journal stays small.
- Valkey also serves as a distributed cache.
- What an environment holds outside git, in Postgres: the settings of every connection (or its switch
  to a built-in mock), a system's instance name, credentials, identifiers, party profiles, API
  products and subscriptions, agreements, number sequences, and whether a connection is stopped. Each
  object has a draft, the version in force and its history, kept for the audit's age and at most 1,000
  changes an object (`docs/ENVIRONMENT-CONFIGURATION.md`).

## 4. Packages, flows and deployment

### Files

A package is a folder with `package.yaml` (name, title, version, exact-version dependencies on other
packages, pinned in `package.lock` by version, content digest, repository and commit). Inside it,
files are found by their `kind`, not their place: `flow`, `endpoint`, `test`, and `folder.yaml` for a
namespace. Each kind has a published JSON Schema. `.git` at a package's root is no part of it.
A package and each of its flows carry a `title` for people to read: 1 to 100 characters, no space
at either end and no control or format character. Two flows of one package never share a title,
without regard to case, width or repeated spaces. The node reads the titles when it installs a
package and keeps them with the flows it runs; a message never reads them.

A flow, shortened from `examples/demo/flows/invoice-async.yaml`:

```yaml
kind: flow
title: Invoice to the partner, accepted first
id: invoice-async
from: { endpoint: http-in-async }
delivery: { mode: at-least-once, retries: { count: 1, interval: 1s } }
recording: { level: all, payload: keep }
limits: { maxBodyBytes: 1048576 }
partitionBy: invoiceId
steps:
  - { type: xsd, id: a00001, schema: flows/invoice.xsd }
  - { type: extractKey, id: a00002, key: invoiceId, xpath: /Invoice/Id }
  - type: route
    id: a00003
    name: By currency
    routes:
      - id: b00001
        name: Domestic
        when: "/Invoice/Currency = 'CZK'"
        steps:
          - { type: xslt, id: a00004, name: toDomestic, stylesheet: flows/invoice-to-partner.xsl }
          - { type: to, id: a00005, name: domestic partner, endpoint: partner-domestic, retryable: true }
    otherwise:
      id: b00002
      name: Foreign
      steps:
        - { type: xslt, id: a00006, name: toForeign, stylesheet: flows/invoice-to-partner.xsl }
        - { type: to, id: a00007, name: foreign partner, endpoint: partner-foreign, retryable: true }
```

Built-in step types: `to`, `route`, `setProp`, `filter`, `extractKey`, `validate`, `split`, `process`. Shipped
step modules: `xslt` (Saxon-HE), `xsd`, `jq` and `mapping`. Conditions are XPath by default.

The built-in steps that read an expression (`route`, `setProp` with `value`, `filter`, `extractKey`, `validate`,
`split`) take an optional `language`: the name of an expression language, in text, XPath (`xpath`) without one. Any other
value, such as a number, an empty text, a list or an object, is refused when the flow loads, at its place and naming the
step: "steps[2].language ('Only domestic'): the language of a filter's condition is the name of an expression language,
in text; without it the step takes xpath".

**Upgrading: a malformed `language` is refused.** Earlier versions refused it only on a router with branches and on a
`setProp`; a `filter`, `extractKey`, `validate` or `split` took it silently and ran its expression as XPath. A flow with
such a step no longer loads: the deploy, `rail8 validate` and `rail8 test` refuse it, and a stored deployment of it is
listed as FAILED when the node starts, its stored messages kept. Before the upgrade, correct each such step: write the
language's name in text (`language: xpath`), or remove `language` for XPath, and deploy the flow again. Nothing is
converted and there is no period in which it is only warned of.

An endpoint names its scheme, direction and options, with an optional overlay per environment
(`environments.<env>.config`), so one flow file is the same in every environment. An option whose
whole value is `secret://<name>` is a secret. A node reads it from its secret store, the only source, in
any option, once, when the flow builds. Tests and validation use a placeholder. A step's option is a secret in
the same way; its code takes it through the API for custom code (part 5). The store
(`docs/SECRET-STORE.md`) keeps each secret sealed in Postgres under a key the nodes hold and Postgres
never does; a change reaches every node without a restart. A key pair whose leaf certificate ends
within 30 days, or has ended, is a WARNING in each node's log once a day, a row of Expires soon on Home, and a warning on
the Secrets screen. No flow is built again for a secret: a flow
of endpoint files takes a changed value at its next deploy, restore or the node's restart, and a
deploy or restore keeps a running flow only when its files and the values its endpoints resolved are
unchanged.

### Step ids and names

Every step of the flow's `steps` and of each process's has an `id`: 6 characters, `a` to `z` and `0`
to `9`, the first a letter, unique in the flow file. The editor gives it when it adds the step and
never changes it, so nobody types one. A flow with a step that has no id, one of another form or one
that another step has too is refused. The editor gives such a step a new id when the flow is opened
for editing (of two steps with one id, the later in the file), as an edit the person saves;
`rail8 migrate` gives ids to the steps of a package written before, and to the ways of its routers. A step's path is the ids from the
outermost call of a process to the step, joined by `/`.

A step may have a `name`: text for people, at most 100 characters, with no space at either end and no
control or format character. Two steps may have the same name; the editor warns of it. A step without
one is shown by its kind, and a call of a process by the process it calls.

Each row of a message's history records its step's path; the arrival's path is empty. The node keeps
each step's labels, from the outermost call to the step, in one document per flow and commit
(`step_labels`, part 3), and the admin API answers each row with its `path` and its `labels` from the
document of the commit the row ran with; when the documents cannot be read, it answers the rows without labels and logs
a WARNING. A screen shows a step by its labels: each one's name, else the
process a call calls, else the title of its type, the calls before the step joined by `›`; the arrival
in words, and a step without labels by its number. No screen shows a path or splits text on `/`. A row
keeps its labels after its step is renamed or deleted. A row written before the paths keeps the name it
was written under as its path and has no labels.

The search by step finds the messages that passed a step by its path (`GET /admin/messages?flow=…&step=…`,
part 10); a renamed step is found under one path. A step that is not recorded (by the recording
level `ends`, `errors` or `off`) leaves no row, and the search by step does not find it.

### Local processes

A flow file may name blocks of steps under `processes`. A step of type `process` runs one where it
stands, inside the same message and under the same id (like a Local Process Call in CPI):

```yaml
steps:
  - { type: process, id: a00005, name: enrich, process: enrichOrder }
  - { type: to, id: a00006, name: dispatch, endpoint: partner }
processes:
  enrichOrder:
    steps:
      - { type: extractKey, id: a00007, name: orderId, key: orderId, xpath: /Order/Id }
      - { type: xslt, id: a00008, name: map, stylesheet: flows/enrich.xsl }
```

When the flow is loaded, each call is replaced by the steps of its process. The message's history
shows those steps, numbered in the order they run and named after the call: `1 enrich/orderId`,
`2 enrich/map`, `3 dispatch`. A call without a name takes its process's: `enrichOrder/map`. The call itself has no row. A step inside a process behaves as if it
were written at the call: a `filter` ends the message, a `setProp` sets its prop for the rest of the
flow, a `split` runs the rest of the flow once per part, and an `extractKey` may set the key that
`partitionBy` reads. `retryable` and `recording` belong to each inner step.

- A `process` step takes only `type`, `id`, `name` and `process`.
- A process may call another process. A process that calls itself, directly or through others, is
  refused. At most 8 processes run inside each other; a deeper chain of calls is refused.
- A flow with more than 1024 steps once its processes are expanded is refused.
- A process that no step calls is allowed, and checked as if it were called.
- A process's name starts with a lower-case letter, then letters, digits, `_` and `-`, at most 64 characters. A problem found while the flow file is read
  names its step as `processes.<process>.steps[<i>]`. A step that fails to build is named by its
  number in the run and its labels, as in `step 'enrich › map' (step 2, xslt)`.

### Routers with branches

A `route` is a router with branches: up to 64 ways, each with an id, an optional name,
a condition and its own steps, and an optional `otherwise` without a condition.

```yaml
- type: route
  id: a00003
  name: By currency
  routes:
    - id: b00001
      name: Domestic
      when: "/Invoice/Currency = 'CZK'"
      steps:
        - type: xslt
          id: a00004
          name: toDomestic
          stylesheet: flows/invoice-to-partner.xsl
        - type: to
          id: a00005
          name: domestic partner
          endpoint: partner-domestic
          retryable: true
  otherwise:
    id: b00002
    name: Foreign
    steps:
      - type: xslt
        id: a00006
        name: toForeign
        stylesheet: flows/invoice-to-partner.xsl
      - type: to
        id: a00007
        name: foreign partner
        endpoint: partner-foreign
        retryable: true
```

This is the end of the demo package's `invoice-sync` and `invoice-async` flows. The package validates, and `rail8 test`
passes a case for each branch, each with the receiver's mock (`partner-domestic` or `partner-foreign`) receiving the
message and the other's receiving none. A router that is last in its list
needs no step after it: each way's last send ends its message.

The message takes the first way whose condition holds, else the `otherwise`; with neither it fails at
the router. A way that runs off its last step goes on with the step after the router, or, when the
router is last in its list, wherever that list goes on (the end of the run, or the step after the call
of a process). An empty way goes straight on.

Steps are numbered depth first: the router, the steps of each way in order, the `otherwise`'s, then the
step after the router, so a run's numbers rise with gaps over the ways not taken. A way adds nothing to
a step's path, and a step's labels read calls › router › way › step; an unnamed way is named by its
condition cut to 100 characters, an unnamed `otherwise` by "Otherwise".

The router writes one row at its own number. A decision is written `ok` under the path of the way it
took, its time covering the conditions only, so "messages that took Domestic" is the search by step
for that way's path; a failed decision is written `failed` under the router's own path. Every way's
path has its labels in the step labels document, so the row reads "By currency › Domestic". A failure
inside a way is that step's own row, recorded and parked at that step; the router's row stays one.
A step is the last when nothing can follow it, so the last step of a way that ends the run is a last
step; a router never is. The flow as the node runs it (`runs` in `GET /admin/messages/{id}`) gives a
router's ways with their paths and labels, so the numbers of each way can be told apart.

What a router with branches refuses, when a flow loads or `rail8 validate` runs:

- `set` in a way: a router runs steps and sets no prop. A `route` with `prop`, the form of earlier versions, is refused with
  "a router no longer sets a prop: give it branches, each with its own steps, or set the prop with a setProp step (type:
  setProp, prop, value or set) before the send by prop".
- `retryable` on the router, since it decides the same each time and a retry would run a whole way again. A step inside
  a way may be `retryable`, as the example's sends are.
- No way, or more than 64, and a way that has no `id` or has one that another step or way has.
- Ways and local processes lie inside each other at most 8 deep: the limit on processes counts both.
- A condition that is not valid for the router's `language`: the error names it by "router › way".
- An at-least-once flow that sets `partitionBy` with an `extractKey` step inside a way. The key is read from every message as it
  arrived, and not every message takes the way.
- A step that reads the whole body, when a body can exceed the store's tree limit, unless a `split` stands on every path
  to it. After a router, a `split` counts only when one stood before it or one stands in every way.
- A plugin step type named `when`, `otherwise` or `end`: the first two name a router's ways, and `end` is kept back for a step that will end a message, which is not built yet.

An empty way is `steps: []` and goes straight on to the step after the router. With no condition holding and no
`otherwise`, the message fails at the router.

A local process may be called inside a way: the example's mapping may be written once, as a process, and called from
each way (`- { type: process, id: a00004, process: toPartner }`).

**Upgrading to routers with branches.** A node of the earlier version refuses a `route` without `prop`, by its schema and
by the step that reads `prop`, so it never runs a flow with branches as if it were the earlier kind of route; it refuses
the whole package, as for any step type it does not know. Upgrade every node, then deploy such packages. Flows and message
history written before are unchanged, and a flow without a router with branches builds the same stages as before and
writes the same rows.

**Carrying a router over from an integration suite.** The meaning carries over by hand, not the shapes: no importer
reads another product's export and writes flows. A condition is an XPath over the body, as written, or one in the
router's `language`.

| In the integration suite | Here |
| --- | --- |
| A router, with its name | a `route`, with its `name` |
| Each route of it, in its order, with its name and an XML condition | a way of `routes`: its `name` and its `when`, the XPath as written, in the same order |
| The default route | the `otherwise` |
| A route that goes on to the next shape of the suite | a way with the steps it holds; when it runs off its last step it goes on with the step after the router |
| Routes that all go on to one later shape | that shape and what follows it stand after the router |
| Routes that go on to different later shapes | the tail they share is a local process, called as the last step of each way that reaches it; when the router is last in its list, the call ends the way and the run |
| A route that ends the message, or ends it with an error | not carried over yet: no step ends a message at its place in a way, with a status or an error |
| A condition on a header or property | not carried over: the router reads the body, and a language over headers, props and keys does not exist yet |

### Setting a prop: `setProp`

A `setProp` step sets one prop for the rest of the run. It is how a later `to` with `byProp` (and a `${prop.X}` template)
learns which party to use. It stands in any list: the flow's, a process's, a way's or an `onError` way.

```yaml
- type: setProp
  id: a00003
  name: Partner
  prop: PARTNER
  value: "if (/Invoice/Currency = 'CZK') then 'domestic' else 'foreign'"
- type: to
  id: a00004
  name: dispatch
  byProp: PARTNER
  endpoints:
    domestic: partner-domestic
    foreign: partner-foreign
```

The step takes `prop` and exactly one of these:

- `set`: a constant of 1 to 256 characters. The step never reads the body.
- `value`: an expression of 1 to 1024 characters in the step's `language` (XPath by default), compiled when the flow is
  deployed, with an optional `default` of 1 to 256 characters.

What the expression selects must be at most one item. One item is the value. Nothing, or an empty string, takes `default`; with
no `default` the message fails at the step with `setprop-none`. Two or more items fail the message with `setprop-many`, even
with a `default`: the step never takes the first of several. A value over 256 code points fails it with `setprop-long` and is
never cut. The prop replaces an earlier value of the same name; the headers, keys and body are unchanged. `retryable` and
`recording` work as on any step, and the row of the step shows the value it set.

A `route` no longer sets a prop. A flow that still has a `route` with `prop` is refused when it loads, with the sentence
above, and so is a package of that kind in `rail8 validate`, `rail8 test` and the admin API; nothing is converted.

Which form to use:

- Many values (a partner's id): `value` is the value in the body, and the send's `endpoints` is the table.
- A handful of conditions: one `setProp` with an if/else expression, as in the example.
- Different steps for each receiver: a router with branches, each way with its own steps and its own send.

**Upgrading from the route with a prop.** A stored deployment whose flow has a `route` with `prop` is listed as FAILED with the
sentence above; the node still starts, and the messages stored for that flow wait, kept and not lost. Before the upgrade,
drain and undeploy such a flow, or change it to a `setProp` step or a router with branches and deploy it first.

### Calls between flows

One flow calls another through the adapter `direct`, which the node ships (like ProcessDirect in
CPI). A call needs no network, and the body is not copied on its way in. Its mock, the testkit's
in-memory adapter under its description, passes the same adapter contract suite. A flow file may not name a key, a prop or
`partitionBy` that starts with `rail8.`: those are the platform's own.

- **Endpoints.** An inbound endpoint `{ scheme: direct, direction: in, config: { address: /orders } }`
  feeds the flow that receives. An outbound endpoint with the same address is the `to` of the flow
  that calls. An address is a path such as `/orders` of at most 256 characters, matched exactly. An
  address has at most one flow on a node, across packages: the deploy refuses a second.
- **What the caller gets.** The receiving flow's own `delivery.mode` decides:
  - `sync`: the caller waits for the callee's whole run and goes on with its reply. The reply's
    headers replace the caller's, and its body is written under the caller's next step: one copy,
    on the reply side only.
  - `at-least-once`: the arrival is saved, then the caller goes on with its message as it sent it.
    The callee has its own retries, failed list and order, and survives a node crash. The saved
    arrival refers to the body the caller holds and stores no second copy.
  - `at-most-once`: the caller goes on at once, and nothing is saved.
- **Ids.** A callee's message has its own id and history. Every message of one chain carries the
  business key `rail8.ref`, the id of the first caller's message, so `?key=rail8.ref:<id>` finds
  them all. The callee's `x-message-id` header is its caller's id.
- **Failures.** A sync callee's failure is the failure of the caller's step, with its fault kind:
  invalid input in the callee parks the caller or answers the caller's sender 422, and the caller's
  failed row names the callee's message id.
- **Duplicates.** A caller's retry hands the message over again: the callee gets it twice, under the
  same `rail8.ref`.
- **Refusals.** When no flow serves the address, the call is refused with "try again". A body over
  the callee's `limits.maxBodyBytes` is refused for good.
- **No cycles.** The deploy check refuses a package whose flows, together with those already running
  on the node, would call each other in a cycle (a flow calling itself included). A flow calls
  another when one of its steps sends to the address the other serves: a step of a process it calls
  and every `byProp` choice count. The problem names the path. When a node starts, a package that
  serves an address a package picked up before it serves, or closes a cycle with those, is listed
  `FAILED`. `rail8 validate` checks the calls against the flows of the package's dependencies too. A
  call to an address that no flow serves is only a warning in the node's log, after a deploy and
  once a node has picked up its packages, so packages deploy in any order.
- **Depth.** At run time a chain of calls is at most 8 deep. The depth travels as the prop
  `rail8.depth`, and a call past the cap is refused for good.
- **Contract.** The adapter's description names, for each side, the field that holds the node-local
  address an endpoint serves or calls (`internal`); the deploy checks use it.
- **Storage.** For a body whose key names another message, the save writes the body's kept
  reference in the same transaction. Retention keeps that reference while any work row points at the
  same place in the journal.
- **Tests.** `rail8 test` runs the real `direct` adapter, a fresh one for each case, so a call runs
  the flow of the package or of a dependency that serves the address. `sent`, `retries`, `dlq` and the wait for the work
  queue count every flow the case's message reached, and a real call counts as a send. A case also
  waits until no delivery of the node is in flight, so an at-most-once callee that waits on a timer,
  such as a retry's backoff, finishes before the case settles. A case's
  mock may stand in for a `direct` endpoint like any other. A test of a flow fed by `direct` sends
  its fixture through a `direct` producer, as a caller at depth 0 would. A package or its dependencies may hold
  flows of both `schemaVersion`s: each case deploys them all with the real adapter's forms, as a node does, and a test of
  `schemaVersion: 1` names the `direct` endpoints of its version's flows by their ids.

### The command line

`rail8 validate` checks a package against the schemas and builds every flow. `rail8 test` runs the
`*.test.yaml` cases of each flow in process, with mock endpoints and a virtual clock, so a case with
retries five minutes apart finishes in milliseconds. It deploys a copy of the package's folder and of
each dependency's, made once before the first case, with no commit and no record, so an edit of the
folders during a run changes nothing in it. Both find the node's modules and load plugins
as a node does (part 5), from `--plugins <dir>` or `RAIL8_PLUGINS`, and read no setting of theirs.
`rail8 lock` writes `package.lock`: it finds each dependency by its manifest's name among the package
folders next to the package (or under `--deps`) and pins the name of its git working tree as the
repository, its `HEAD` as the commit and that commit's content digest; a dependency that is not at the
root of its working tree, or whose files differ from its `HEAD`, is refused. `rail8 validate` and
`rail8 test` read each dependency's files from its pinned commit in that folder of repositories, through
the git seam the node will use, and the package itself from its working folder. A node still resolves
a dependency by its content among the packages it holds.
`rail8 migrate <dir> --config <dir>` moves a package from endpoint files to systems and connections: it rewrites its
flows of `schemaVersion: 1` and their tests in place at `schemaVersion: 2`, changing only the lines that name an endpoint,
and writes outside it the configuration's import files of a system and a connection for each endpoint a flow sends
through or polls, one folder for the base values and one for each environment an override names. It deletes nothing.
`rail8 deploy <repository> <commit|ref> --expect <commit|none|any>` asks a node's admin API to deploy
that commit of that repository over the state `--expect` names (`POST /admin/deploy`) and prints the
node's answer; without `--expect` a deploy is a usage error and sends nothing. `--check` deploys
nothing, needs no `--expect`, and answers the state as `replaces`.
It sends `RAIL8_TOKEN`, or, while the shared token lasts, `RAIL8_ADMIN_TOKEN` when that is not of the
emergency key's form; a value of the key's form stops it before anything is sent.
`rail8 user add <name> [--role <role>]` makes a person through a node's admin API with
`RAIL8_ADMIN_TOKEN`, the emergency key, and prints their first password; it makes the first
administrator. `rail8 bootstrap --admin <name> --deploy-account <name> --token-file <path>` makes the
first users of a stack that starts itself: the administrator with the key, a login with the first
password, a new generated password printed once, and in that session a technical account with the
developer role whose token it writes to the file. `rail8 key new` prints a new emergency key and
sends nothing. The commands that call a node refuse, before anything is sent, a plain `http://` URL whose host is not loopback (`localhost`,
`127.0.0.0/8` or `::1`, as written, never resolved), unless `RAIL8_ADMIN_TLS=off`; for `https://`
they trust the JVM's certificates, or only those of the PEM file `RAIL8_ADMIN_CA`.
`rail8 new-adapter` writes the skeleton of a new adapter as a git repository with a first commit
(part 5). `rail8 <module> [arguments]` runs the command that the module of that name brings, and
`rail8 help` lists each module's command after the CLI's own (part 5); both load the modules of the
CLI's class path only, never `RAIL8_PLUGINS`.

### Deployment

One commit of a package's own git repository is what runs (`docs/DEPLOY-FROM-GIT.md`). A deploy
names a repository, a commit and the state it expects to replace: `POST /admin/deploy` with
`{"repository", "commit", "expect"}`; in `dev` and `ci` the commit may also be a ref, such as `HEAD` or
`main`, resolved at the fetch. `expect` is the commit of the package's record, `none` when the pool
records no such package, or `any`, the blind overwrite, which the audit row records. Under the pool's
lock, once the commit names the package, the node compares it with the record and refuses another
state (412 with `replaces`, the state the pool holds), changing nothing. A check may leave `expect`
out; its answer, as the deploy's, names `replaces`, so a client checks, then deploys expecting it. A node reads the
repositories under one base, `RAIL8_GIT_BASE` (a `file://` base only in `dev` and `ci`), each by its
name, with the package at `RAIL8_GIT_PATH` in it, through a JGit cache in its data directory that is
not state: a commit the cache lacks is fetched within `RAIL8_GIT_TIMEOUT`, and with `RAIL8_GIT_REF`
set the commit must be reachable from that ref. A bad request, a closing node and a deploy or undeploy
already running on any node of the pool are refused before any fetch. The package's folder in the commit is
written to `packages/<name>/<content hex>/` in the data directory, keyed by its content digest, and
each dependency's from the repository and commit `package.lock` pins.

Then the node deploys that folder: it checks the package, builds every flow and computes each flow's
hash over its file, every file it read and its endpoints' options. Every problem is one line of one
answer (422), and nothing has stopped; with `?check=true` the node answers there and changes nothing
but its cache. The flows whose hash changed are replaced; the others keep running. The commit point
is a row in `deployments`: the repository, the commit, the content digest and the pins. No flow the
deploy brings takes a message, claims a work row, takes a hand-off or polls before that row is written.
The node closes the ways in of the flows it replaces (their consumers stop, which frees their listener,
path, address or place), while their workers and deliveries go on with what they hold. It starts the
new flows shut: an entry or an adapter's input answers `busy` (503 with `Retry-After: 1` over HTTP, a
retryable Nack for a direct caller) before it reads a body, a worker claims nothing, an exclusive input
is not granted its place, and a listener built only on a component's default bridge starts later. A
drain the version needs is built from what its mark copies and starts shut too. Then the row is written,
and only then the node opens the new flows one by one, waits for the start of each listener that starts
at the opening, lists them, and retires what they replace. A
start that fails, a row known not written and a write whose answer is lost open nothing the deploy
prepared: the new flows stop, and the closed ways in open again through fresh consumers of the old
flows, with nothing of them built again. The workers of the old and the new version of a flow run side by
side on the node from the opening to the retire. The store decides a failed write of that row, or of its
delete by an undeploy, by where the write stood, never by the type of the error: a failure before the
`COMMIT` was sent, or the store's bound passing first (it closes the connection and never sends the
`COMMIT`), wrote nothing. An `ERROR` reply to the `COMMIT` of a class a commit is refused with can come
after the commit landed, so the store reads it on the pool: the token the write drew into `deploy_pool`
is there, and the write succeeded; else the write's transaction aborted, and nothing was written; else
the outcome is unknown and the lock's connection closes. A `COMMIT` whose reply was lost, came as `FATAL`
or `PANIC`, or did not come within the bound, and the node's own longer wait passing, leave the outcome
unknown too: 500 `deploy-record-unknown` ("this node runs what it ran before and follows the pool's
record"), an audit row with `outcome: unknown` written within the stop deadline, and, once the locks are
released, a tick of the node's follow at once rather than at the next five-second tick. Until then the
node runs the version before. A way in that does not open again after a refusal, or a consumer that does
not start when a node starts and picks up the deployed packages, is tried again by the node on its own
(part 5); its flow is listed `FAILED` only when its consumer cannot be built at all, until the next deploy.
Undeploy is `DELETE /admin/packages/{name}?expect=`, over the state it expects as a deploy: the commit of the
package's record, or `any`; another commit is 412 with the one the pool records, and nothing changes. `rail8 undeploy`
sends it. A package that pins it runs on from its pin's own commit.
A rollback is a deploy of an earlier commit.

Every environment takes deploys and undeploys. A deployed one takes only commits reachable from its
`RAIL8_GIT_REF`, so the same commit moves from dev to test to prod; what differs per environment
stays in the files' overlays and `secret://` names. A deploy with no origin (`rail8 test`) is `dev`
and `ci` only. A node restores every record at its start, before its admin port opens: the commit is
read from its git cache, or fetched, and the content checked against the record. A package that
cannot be read, or whose content differs, is listed `FAILED` with the reason and the others run; once
the git host cannot be reached, the restore fetches nothing more.

A node checks its git credentials on its own, so a token that stopped working is seen before a deploy
or a restart with an empty git cache fails on it. At its start, and then `RAIL8_GIT_CHECK_EVERY` (15
min by default) after each check ended, it lists the refs of one repository it runs, the first
package by name from git, with the pool's credentials, within `RAIL8_GIT_CHECK_TIMEOUT` (10 s). It
fetches nothing and holds no lock of the cache. The outcome is `WORKING`, `REFUSED` (the credentials
refused, or the repository not found, as a host answers for a repository the token no longer reaches)
or `UNREACHABLE` (timed out, or the transport failed). It is logged once per change, with the git
formatter's text only. `/health` shows the state and when it was checked, `GET /admin/git` the
repository and the reason too. Refused credentials change no check: messages keep flowing.

The nodes of a pool deploy as one. One deploy or undeploy runs at a time per pool: it holds a
Postgres advisory lock, taken without waiting on a connection of its own, and a second one on any
node is 409. Each write of a record raises the pool's generation in the same transaction, compared
with the generation read under the lock. A node whose generation is behind installs and undeploys
what the records name before it plans. Every 5 s, on its injected timer, each node follows the
records: it installs a record whose content it does not run, undeploys a package from git that has
no record, and tries again a package it could not install. A package that ran keeps its old version
while a newer record does not install; it is listed behind, and `/health` is `DEGRADED` meanwhile.

Each node writes what it runs into `node_packages`, after its restore and after each deploy, undeploy
and tick in which that changed, once its locks are free: one transaction that holds its row of `nodes`
and writes only while that row carries its own epoch and a lease not released, so an old incarnation
writes nothing after a newer one joined. A write that fails or does not answer within the stop
deadline is a WARNING, never the deploy's answer, and the next one writes again; no other starts while
one runs. `GET /admin/pool/packages`, on any node, answers the pool's records and the rows of each node
whose lease holds, of its current epoch, in one read: a follower that runs an older commit until its
next tick, and why a node runs behind. Nothing reads these rows to decide anything.

A flow retires when the pool no longer runs it at-least-once: a redeploy removes it or changes its
delivery, or its package is undeployed. The write of the record marks it in the table `retiring`,
with a copy of the record. The work queue admits a message only for a flow a record runs
at-least-once, a mark retires, or the node runs before its record is written: a node that still runs
the flow until its next tick writes into the drain, and a write after the mark ended is refused with
nothing kept. Each node, once it stops the flow, starts its drain: the flow built again from its
directory, with no consumer, running what the work queue holds of it. A tick ends the mark of a flow
with no work row left, under the flow's advisory lock that every admitted write holds until it
commits, and stops a drain once no mark names its flow and the queue holds nothing of it; the
package's directory goes then. A redeploy that runs the flow at-least-once again ends its mark and
its drain. At its restore, and at each tick, a node builds the drain of each marked flow it runs no
drain of and does not run at-least-once itself, unless the work queue holds nothing of it: a node that
restarted while the flow drained, or one that never ran it. The mark's copy of the record is installed
as a restore installs a record, and only that flow is built, with no consumer. A drain that does not
build or start is a WARNING, `UNDRAINED` in `/health`, and every tick tries again.

A record of what runs per flow is built beside the record per package, and nothing calls it yet: the
deploy, the work queue and the listings still read and write `deployments`, `retiring` and
`node_packages`. Its tables are `deployed_flows`, one row per running flow (`<package>/<flow>`) with
the commit it runs and its delivery; `draining_flows`, the mark of a flow that only drains, a copy of
the at-least-once row it ran under; `flow_connection_uses`, the connections each row and mark uses;
`ran`, every flow ever deployed with its first and last deploy, at most 200 000, past which a write
forgets the oldest that have no row and `deploy_pool.ran_since` says from when the rest is complete;
and `node_flows` with `node_reports`, what each node runs per flow, replaced whole per pass under its
epoch and lease. Its store, `FlowRecordStore`, has an in-memory and a Postgres version that pass one
contract suite. Its lock is the pool's advisory lock; a write of a few lines, each a deploy or a
removal of one flow that names the commit it expects to replace, is one transaction that raises the
generation by one, writes nothing when the generation moved, marks each at-least-once flow it removes
or makes another delivery, ends the mark of a flow that comes back at-least-once, writes the flows'
secret uses and an audit row per line, and refuses a pool past 5 000 flows or 5 000 marks. A mark's
end raises the generation too, and only once no work row of the flow is left and no admitted write
of it is open.

**Planned**
- Systems and connections replace the endpoint files (#443). A system and its connections are
  objects of the environment, and git holds nothing of them: a deploy refuses a package that still
  holds a system file. A flow names a system and a
  connection, and a deploy refuses a flow whose connections are not set, or not complete, in the
  environment it is deployed to. Differences between environments are no longer overrides in files:
  they are entered in each environment, whose store (`docs/ENVIRONMENT-CONFIGURATION.md`) is built
  before a node reads it, with no file of the environment in between. How a flow names a system of
  another package and whether one release reads both shapes are settled by #443.
- The secret store's screens, credentials and key pairs in adapters, and the git credentials from the
  store (`docs/SECRET-STORE.md`); today the store is written through the
  admin API.
- Credentials of the callers of a flow and the check at the entry of every message
  (`docs/WHO-MAY-SEND.md`); today the HTTP adapter does not check its caller. A credential belongs to
  a system and is entered in the environment; a caller's password or key is held only as a verifier.
  The flow names who may send, or switches the check off with a reason. An unknown caller gets 401 on
  every path, before any byte of its body is read. A limit per caller is counted in Postgres for each
  sending system.

## 5. Components, steps and their mocks

### The component contract

A component has a scheme, two forms that describe what its endpoints set, a consumer, a producer and a
health check. It may also declare its prefix on the node's HTTP port, say which host and port its consumer
listens on when it takes connections on a port of its own (two endpoints may not share one), whether
it polls something other nodes could poll too, what identifies a delivery, and which target system a
producer calls.

- The **forms** (`Component.forms()`, types in `dev.rail8.api.settings`) are two: the connection
  form, what is the same for every flow that talks to one system (where it is, how to log in), and
  the flow form, what one flow sets on its use of it (a path, a directory, a polling interval). Each
  lists its fields: name, a short English label, a help text, type (text, secret, whole number, true
  or false, one of a list of labelled choices), whether it is required, its default, its tab,
  whether it serves in or out endpoints, the choice or switch it is shown by, its bounds or pattern.
  A rule may require exactly one of a few fields. The reach says, for each direction the component
  serves, whether a use of it reaches a connection; a direction it does not serve is refused at
  deploy, naming the endpoint. Only the internal adapters `direct` and `mock` send without a
  connection: any other component whose out direction reaches none refuses the node's start. The
  platform supplies the tabs general, retry, recording and security; a component adds only its own.
  The forms serve three readers: the deploy and `rail8 validate` check every endpoint file against
  them (an unknown key, or one of the other direction, is refused), the admin API serves them
  (format 2, with a text key for every label: `<scheme>.field.<name>.label`, `.help`,
  `.choice.<value>`, `<scheme>.tab.<id>`, and `rail8.tab.<id>` for a common tab), and the UI draws
  its screens from them. A hidden field is never required, and the empty string is no value.
  Forms that cannot be built, or are null, refuse the node's start, naming their owner; so does a
  plugin's component of the scheme `rail8` or `step`, or of one that starts `rail8.` or `step.`:
  the platform's own texts and the steps' are keyed under them. An adapter's description also
  declares its own texts beside its forms: its title, the name people read for it, under
  `<type>.title`, and each phrase it says, a code and its English template, under
  `<type>.phrase.<code>`; `build()` refuses a title or template a screen could not show, and
  `say(code, ...)` makes the declared phrase. A title is plain text; a template is in the phrase
  syntax, `{name}` placeholders with every other character literal; a translation of either is an
  ICU message, in which an apostrophe before a brace quotes it. An adapter without a title loads
  with one WARNING naming its type and jar, and adapters that share a title with one WARNING per
  title. A component's jar may carry its translations of those texts,
  `META-INF/rail8/texts/<scheme>/<language>.json`, and the platform's own are in the runtime's jar
  under `rail8`; the node reads them as it builds its components, leaves out a bad file with a
  WARNING, leaves out alone a key its component does not declare, with one WARNING per file, and
  serves each at `GET /admin/components/<scheme>/texts/<language>`. The UI lays them over the
  English. It names every adapter by its title, in English at once and translated once its texts
  are read, and never by its scheme: an adapter without a title reads "An adapter without a name"
  and sorts last, and a scheme the node does not serve reads "An adapter this node does not have".
  A form that describes nothing (`Settings.NONE`) takes every key the other form does not.
  None of this is read on a message's path: the node reads the description and the files once, at
  load. The adapter contract suite requires a title, and fails a case in which the adapter fails
  with a phrase of its own that it does not declare or declares with another template; it checks
  the failure's outermost phrase only, as its cause may be another adapter's.
- **An endpoint file of `schemaVersion: 1`** is one use of the forms. The node splits its config, the
  environment's overlay applied: the connection form's fields become a `Connection` whose key is the
  endpoint's id (a secret field's value a `Secret` handle, read by the adapter through
  `Connection.secret`), the flow form's fields the settings of the use, both with their defaults.
  A consumer is built from an `Inbound` (the flow, the connection when the in direction reaches one,
  the settings, the body limit), a producer from an `Outbound` (its connection), and each send
  carries a `Call` (the flow and step, the settings, the reply's limit). On a connecting out endpoint
  `maxBodyBytes` is that reply's limit; on an in endpoint `flow` and `maxBodyBytes` are the node's. A
  connection field's pattern is not checked on such a file, so what it may hold today still deploys,
  an http URL with user info among it; a flow's hash is the same as before.

- **The node's HTTP port** (`RAIL8_HTTP_HOST`, default 127.0.0.1, and `RAIL8_HTTP_PORT`, default
  8080) is one port shared by every component that takes HTTP requests, as in SAP Integration Suite,
  where the HTTPS adapter serves `/http/<address>` and the SOAP adapter `/cxf/<address>` on one host.
  A component declares its prefix (`Component.httpPrefix()`): `/` and one segment, such as `/http` or a
  plugin's `/webhook`; `/rail8` is kept for the platform. An in endpoint of it names the rest of the
  path in its `address` option (`/orders`), so `http` serves that endpoint at `/http/orders`, matched
  exactly; an address is written as it is, never as a secret reference. A prefix of the wrong form, a prefix two components declare, or one whose component
  describes no `address` refuses the node's start, naming the owners, and `rail8 validate` reports it.
  Behind a proxy or a published container port, senders call the port at another URL than the one the
  node binds: `RAIL8_HTTP_ORIGIN` names it (`https://rail8.example.com`; `http` or `https`, a host and
  an optional port, nothing after them). The node binds and routes nothing by it; `GET /admin/components`
  tells it with the node's environment and each component's prefix, so that the UI can show the URL
  senders call.
  The deploy refuses two flows at one path, within a package or against another package's running
  flow; a redeploy keeps its own paths. The consumer mounts its endpoint on the port when it starts
  and closes the mount when it stops (`HttpIngress`, reached through `ComponentContext.http()`), and
  answers each request by its own protocol: methods, body limit, streaming into the blob store and
  the status from the flow's answer are the component's. The node answers only what no mount can:
  404 for a path no flow serves, 503 with `Retry-After` for a deployed flow's path while it has no
  mount (a redeploy's swap, a restart, a stop, and until the node is ready), and 500 for a request
  whose handler threw before it wrote the response head (a reset after). The port binds at start
  before the packages are restored. A mount's close waits for the requests it took to answer or lose
  their connection, and resets those still open at the stop deadline, counted from that close.
  Components are trusted code and share the node's event loops: a mount's handler never blocks. The admin API and the peer link keep ports of
  their own: an HTTP port equal to either refuses the start, and the deploy refuses a component's
  own listener on any of the three.
- A **consumer** calls the flow's handler for every message and finishes its protocol from the
  answer: *accepted* (the message is durable; the sender may let go), *reply* (sync), or *refused*,
  either "try again" or for good.
- A **producer** sends an envelope by streaming its body and returns the party's reply. It sends the
  message id as `x-message-id`. It may be retried; each try opens the body again.
- **Back-pressure**: a flow with no room answers "try again" before anything runs; an HTTP consumer
  turns that into 503, a poller ends its round and tries later. Sends to one target system are
  limited in number (`RAIL8_TARGET_*`).
- **Restart.** A consumer whose start fails, or that breaks after it (`Consumer.broken()`: its
  connection dropped, its listener closed), is stopped, and a fresh consumer of the same endpoint is
  started after 1, 2, 4, 8, 16 and then every 30 seconds, with no operator; the count starts again
  once a consumer ran for 30 seconds. The node and its other flows keep running. A polling
  consumer's next one starts only once the one before it stopped; any other's waits at most the stop
  deadline. Meanwhile the flow is listed `RESTARTING` (worked out on the spot, never stored), the
  `deployments` health check is DEGRADED, naming the flow, its failures in a row and the next
  attempt, and `GET /admin/flows` adds the cause. The first failure in a row is logged as a WARNING,
  those after it as DEBUG, and a consumer that runs again as INFO.

Components today: `mock`. `http`, `direct` and `sftp` are adapters: the inputs of `http` are served
on the node's HTTP port under `/http`, and each send of its connections ends with the party's reply;
`direct` receives and sends between the flows of one node, with no connection; `sftp` reads a
directory of its connection in rounds, at the flow's `from.schedule`, deletes or moves a file only
once the flow took it, and sends nothing.

### Steps

A step module registers a `StepFactory`: a type name, a JSON Schema for its options, and whether it
reads the whole body or streams it. It is built once at deploy time from the step's options and the
resources it may keep (clock, timer, ids, blob store, files of its own package). An expression
language (XPath today) is registered the same way.

A stylesheet of the `xslt` step and an XPath expression read nothing while a message runs. Every
function, element, attribute, output method, encoding, serialization parameter and collation they
may use is on a list the module holds; whatever is off it does not build, and a value computed off
its list at a message fails that message with a fixed sentence that names neither the value nor the
expression. The build reads the stylesheet the step names, every module it includes or imports and
every entity they declare, from the package and its dependencies only, and hands them to Saxon under
names of the form `rail8:///path` (the package) and `rail8://dependency/path`: no folder of the node
reaches Saxon, a result or an error text. A build refused for a reference names the module and the
reference as written when it is relative, and an absolute reference by its kind only. A static
expression (`use-when`, a static variable, a shadow attribute) is evaluated at one fixed instant in
UTC, whatever the node's clock and time zone. A compiled stylesheet serves another build only when that
build reads files of the same names and the same bytes.

### Plugins

A plugin adds components, step factories and expression languages to the node's built-in steps;
a module may also bring services of the admin API and a command of the command line.
The step modules that ship with the platform (`jq`, `mapping`, `xsd`, `xslt`) are plugins on the
node's class path, called modules; the node names none of them in code. The `direct`, `http` and
`sftp` adapters ship on the class path too, each named in its jar's
`META-INF/services/dev.rail8.api.adapter.Adapter`; the node builds them after the plugins' components. The node's distribution is a build of its own, `platform/node`, with no code: its
jar's manifest names `Main` and a class path in the `lib/` folder beside it, which holds the runtime
and the shipped modules. The runtime's build brings the modules for its tests only, and the CLI gets
them from the node's build. Other plugins are jars, or folders of jars, in the folder that
`RAIL8_PLUGINS` names. Each implements `dev.rail8.api.plugin.Plugin`, named in the
`META-INF/services/dev.rail8.api.plugin.Plugin` of its own jar: a name, the api version it was
built against, and what it adds. The api is 0.5.

At start the node finds its modules on its class path (Java's `ServiceLoader`), in name order,
then loads every entry of `RAIL8_PLUGINS`, in name order. Modules and plugins share one space of
names, and `rail8` stands for the platform itself. The node logs each one: module or plugin, its
name, its version (its jar's `Implementation-Version`, else `-`), its api version, the SHA-256 of
its jars (`-` for a directory) and where it came from; `GET /admin/modules` lists the same, with
what each brings. Their components are built over the node's
`ComponentContext` (Vert.x, blob store, ids, timer, clock, the node's HTTP port), inside the node's
start; building them opens nothing.

- **Settings.** A plugin's settings are the variables `RAIL8_<NAME>_<KEY>` of the node's
  environment, its name in upper case with each dash an underscore: the jq module reads
  `RAIL8_JQ_MAX_RECURSION_DEPTH`. `PluginSettings` reads each as a whole number within its range;
  one out of its range or no whole number refuses the start, naming the variable.
- **Isolation.** A module shares the node's class loader. Each plugin of `RAIL8_PLUGINS` has a
  class loader of its own. It sees the JDK, its own jars, and from
  the node only `dev.rail8.api`, `io.vertx.core`, Netty and SLF4J, so two plugins may bring two
  versions of one library. The thread's context class loader is the plugin's during each call into
  it.
- **Add, never replace.** A name, scheme, step type or language the node already has (a module's,
  a built-in step's, or another plugin's) refuses the start and names both owners, such as
  `module xslt` and `plugin acme.jar`; so does the scheme `mock`. A plugin
  brings no mock: `rail8 test` stands the testkit's in-memory adapter in for its adapters' schemes
  and the `mock` component in for its legacy components' schemes.
- **Acknowledgement and back-pressure** are a consumer's `Future<Ack>`: accepted, reply, or refused
  (retryable or for good). A sealed type such as `Ack` never gains a variant a plugin did not opt
  into.
- **Compatibility.** In 0.x a node loads plugins of its own api major.minor only; from 1.0 on, of its
  major and a minor up to its own.
- **Limits.** At most 64 modules, 64 plugins, 512 jars per plugin and 256 contributions of each
  kind per module or plugin.
- **Admin services.** A module may bring services of the admin API (`AdminService`), each one
  route: `GET` or `POST /admin/modules/<module name>/<path>`, the path 1 to 4 segments of
  `[a-z0-9-]{1,32}`. The node builds them once, at its start, over the module's settings;
  `rail8 validate` and `rail8 test` never do. A plugin of `RAIL8_PLUGINS` that brings one, two
  services of one module with the same method and path, and a path outside the rule refuse the
  start. A service keeps no state between calls.
- **A call of a service** runs behind the admin API's browser guard and token, on a virtual thread
  of its own, and may block. It is given the request's JSON as it came (`""` for a `GET`) and the
  node's clock. At most 4 calls of one module run at once, and a fifth is 503 at once; a call
  holds its place until it returns. Before the call, a body over 16 MiB is 413, a `POST` that is
  not `application/json` 415, and bytes that are not UTF-8 400. A valid reply, at most 16 MiB,
  goes to the client as it is: 200 or 201 with JSON, or 400 to 599 with a problem (RFC 9457) of
  the same status. Any other reply, and an exception, is a 500, logged with the module and the
  path. The call's thread is interrupted when its client goes away and when the node stops. The
  node's own answers are problems of type `urn:rail8:admin:problem:<slug>`: `too-large`,
  `unsupported-media-type`, `not-utf-8`, `busy` and `invalid-reply`.
- **A command of the command line.** A module may bring one command (`Plugin.command()`), named
  after the module: `rail8 mapping compile <dir>` would be the `mapping` module's, with `compile`
  its own argument. Every load takes it and its usage once, after the steps and languages, and
  neither opens anything: the node's start, `rail8 validate`, `rail8 test`, `rail8 help`, `rail8 new-adapter` and
  `rail8 <module>`. Refused, naming it: a plugin of `RAIL8_PLUGINS` that brings one, a module named
  `validate`, `test`, `lock`, `deploy`, `new-adapter` or `help` that brings one, and a usage of more
  than 16 lines, a line over 120 characters, or a control or format character other than the line
  break. Only the CLI runs a command, once, on its own thread, given the arguments after the name,
  the process's environment, stdout, stderr and the clock. It returns the exit code: 0 done,
  1 problems, 2 a usage error, after which the CLI prints the command's usage. Any other code, and
  what it throws, is one line on stderr and 1. No shipped module brings one yet.
- **The list.** `GET /admin/modules` answers each module, then each plugin, as they loaded: its
  kind, name, version, api, SHA-256 and where it came from (`null` where the log line says `-` or
  the class path), and what it brings: the schemes of its components, its step types, its
  languages, its admin services (by path, then method) and whether it brings a command.

A refused module, plugin, setting, step type, language, admin service or command stops the node with exit 2
before Vert.x starts; a refused component, with exit 1. `rail8 validate` and `rail8 test` load the same plugins, from `--plugins` or
`RAIL8_PLUGINS`.

### Writing an adapter plugin

An adapter plugin is built with the development kit alone: `rail8-api` (the `Plugin` and
`Component` contract, `provided` scope: the node has it, and Vert.x core with it) and, for its
tests, `rail8-testkit` (the contract suites `ComponentContract` and `PollingConsumerContract`,
the fakes `FakeRuntime`, `FakeClock` and `FakeTimer`, and `RecordingComponent`, the mock of any
scheme). `examples/webhook-plugin` is a sample: its own Maven build, a component of the scheme
`webhook` (an HTTP consumer and producer), and a package that uses it.

What a component promises the node:

- **Acknowledgement.** The consumer hands each message to the flow's handler and finishes its
  protocol only from the `Ack` the handler's future completes with: `Accepted` once the message is
  durably saved, and only then may the sender let go; `Reply`, the flow's answer, for a sync flow;
  `Nack`, refused, either for good or "try again". A handler that fails, or answers nothing, is
  not an acknowledgement: the sender must not take the message as delivered. The handler runs on a
  virtual thread of its own for each delivery, never on an event loop.
- **Entry.** A consumer enters each caller before it reads a byte of the message: it hands what the
  caller presented (`Presented`, of the kinds `reads()` names) to the node's `Entry`, which answers
  the handler that takes that one message once, or fails with a `Refused` that the consumer answers
  in its protocol (`HttpIngress.refuse` on the node's HTTP port, which writes the answer). Only an admitted message is stored and run.
  An adapter that reads credentials overrides `consumer(Inbound, Entry)`, or the node refuses to
  start; the node admits every caller for now.
- **Back-pressure.** A flow with no room answers a retryable `Nack` before anything of it runs;
  the consumer turns it into the protocol's "try again later" (503 for the sample). A producer
  names the target system it calls (`target`, `scheme://host:port`), and the node limits the sends
  in flight to one target (`RAIL8_TARGET_*`), shared by every flow that sends there.
- **Sending.** A producer streams the body from a fresh `open()` on every send, so a retry sends
  the same bytes again; it sends the message id as `x-message-id`; a bounded send is cut, failing
  with a retryable `NackException`, when its deadline runs out, and never starts with none left.
- **Stopping.** A consumer's `stop()` takes no new message, waits for the deliveries in flight
  and lets their answers reach the senders. The node starts and stops each consumer once.
- **Breaking.** A consumer that stops working on its own after its start fails `broken()` with
  the cause; the node then stops it and builds a fresh one with the same endpoint and handler. A
  stop is not a break, and a failed answer of the handler is that message's failure. A consumer that
  cannot break once started, such as one that mounts its endpoint on the node's HTTP port, keeps the
  default, which never completes.
- **Address.** An adapter that takes HTTP requests declares its own prefix on the node's HTTP port,
  as the built-in `http` does, lists `HttpIngress.ADDRESS` among its in settings, and mounts each in
  endpoint there; the sample's prefix is `/webhook`, the template's `/<scheme>`. It opens no server of
  its own. An adapter of another protocol that accepts connections says where with `listensOn`.
- **Forms.** `forms()` describes every field an endpoint may set, the same on every call; the
  node checks endpoint files against them and the UI draws its screens from them. `flow` and
  `maxBodyBytes` are the node's and are no field of them. A secret is read through
  `Connection.secret(..)` when it is used, never kept as text.
- **Api version.** A node loads only plugins built against its own `rail8-api`; one built on api
  0.3 is refused with a line that names its version and says to build it again on the node's.
- **Upgrade.** Every node is upgraded before flows that poll or hold a lasting connection run: a node of
  the release before holds its input in Valkey, so it and a node of this release would receive on one
  input together. `RAIL8_POLLER_LEASE_TTL` and `RAIL8_POLLER_LEASE_RENEW` are no longer read. A
  node needs Postgres 17 or newer: on an older one, an input that runs on one node at a time is never
  granted. `sftp` receives in rounds: a flow names it in `schemaVersion: 2` with its `from.schedule`,
  a flow of `schemaVersion: 1` from an sftp endpoint is refused, and `intervalMs` is not read. From
  the first public release on, an upgrade must not stop running flows.
- **Endpoint files.** An `http` out endpoint without `url` and an `sftp` endpoint without `host` are refused with
  `is required`; both took the endpoint's id as the host before. An out endpoint's `maxBodyBytes` is optional: without
  it, the reply's limit is the flow's `limits.maxBodyBytes`.

Build, test and install:

1. **Build.** A plugin's jar holds its classes and a
   `META-INF/services/dev.rail8.api.plugin.Plugin` naming its `Plugin`. A library it needs goes
   beside it: the plugin is then a directory of jars.
2. **Test.** The component's test extends `ComponentContract` (a polling consumer's,
   `PollingConsumerContract` too). Its mock, `RecordingComponent` for the plugin's scheme, passes
   the same suite; code that uses the scheme is tested against the mock, with no socket.
3. **Check a package.** `rail8 validate --plugins <dir> <package>` and
   `rail8 test --plugins <dir> <package>` build and run a package that uses the plugin.
4. **Install.** Put the jar, or the directory, into the folder that `RAIL8_PLUGINS` names and
   restart the node. It logs the plugin's name, version, api version and SHA-256.

For the sample, `mvn -f examples/webhook-plugin/pom.xml verify` (after the platform is installed)
runs its contract tests and writes the jar into `examples/webhook-plugin/target/plugin`, a folder
to give to `--plugins` or `RAIL8_PLUGINS`.

Two tools start a new adapter and run it (`docs/ADAPTERS.md`):

- **Template.** `rail8 new-adapter <dir> --scheme <scheme> [--package <package>]` writes the sample
  under the new scheme, Java package and class names: its build, the adapter with its description and
  forms, the service file that names it, the contract tests of the adapter and of its mock, its own
  tests, and a package that
  uses it, as a git repository on `main` with a first commit. It builds and passes the contract suite
  as written; the comments marked `HTTP:` are where another protocol goes. The cli jar carries the sample's files, copied at build time. A
  scheme the node already has, `rail8`, a name that is not a valid scheme or Java package, and a
  folder that is not empty are refused.
- **Local run.** `bin/run-adapter <dir>`, in a checkout with the platform built, builds the
  adapter's jar, starts an empty Postgres in Docker on a free port and a node of environment `dev`
  with the adapter's `target/plugin` as its plugins (admin API on `127.0.0.1:18081` with an emergency
  key made for the run, its HTTP port on `127.0.0.1:18090`), makes its first users with
  `rail8 bootstrap` and gives the technical account `deploy` the roles `operator` and `message-bodies`,
  deploys `package/` with that account's token as the adapter's `HEAD` commit holds it (one line says so
  when the folder differs from `HEAD`), starts a party that echoes on `127.0.0.1:18091`, and runs the
  UI with the adapter's folder as its working folder, without a login, as `deploy`, until Ctrl+C. A taken port or a missing tool
  stops it before it starts anything.

### The API for custom code

A step factory, a plugin's or the node's own, gets `services()` among its resources: the step's
secrets and a cache. With the envelope (read it, return a new one) and standard Java logging (its
lines go to the node's log and to the message's history), that is what custom code works with, as a
script in SAP Integration Suite works with security material.
`HmacSignPlugin` in the runtime's tests is a sample step that uses all of it.

- **Secrets.** `secret(step, key)` takes the step's option `key`, whose whole value must be
  `secret://<name>`, while the flow builds, and returns a `Secret`: its reference, and its value,
  read from the node each time the step asks for it and never kept in the flow. A literal value is
  refused without being shown. A secret that is not set refuses the deploy, naming the step, the
  option and the name to enter in the secret store; the deploy also checks every `secret://` value
  anywhere in a step's options. `rail8 validate` and `rail8 test` read every secret as
  `https://secret.invalid/`. In a flow whose steps took secrets, a failure of a step that a factory
  built has every one of those values replaced by its reference in what is recorded, parked, logged
  and answered; its kind and whether it is retried stay as they were.
- **Cache.** `get(key, loader)` returns the value kept under `key`, or runs the loader and keeps what
  it returns for its time to live (at most 24 h): a token fetched an unusual way, a key derived once
  a day. Keys are up to 256 characters, values up to 64 KiB. The steps of one type in one package share
  their keys, and no one else sees them; entries stay across a redeploy. `remove(key)` forgets a key, and
  a load under way is not kept. On a 401 a step calls `remove(key, token)` with the token that failed,
  exactly as `get` returned it, then `get` again, and calls the party once more, never in a loop: the
  cache forgets the key only while it still keeps that token, and leaves a load under way alone. Of K
  messages that see one token fail at once, the first forgets it and the others find the next token or
  wait for its load, so one load fetches it for the pool, as `get` loads a key once. A `get` right after
  the remove can, rarely, still return the token that failed.
  - With Valkey, the nodes share the cache, so a party that limits token requests sees one per
    pool. A key loads on one node at a time while that node holds the key's lock, which it renews
    every 3 s and which lapses 10 s after its node stops. A node that stalls for longer, or a Valkey
    that fails over to a replica without the lock, can let a second node load; only the load that
    still holds the lock is kept. Callers on other nodes ask Valkey again, 10 ms apart doubling to
    200 ms, for at most 30 s, and fail when the load they waited for failed. A value lives in Valkey
    for its ttl and is AES-256-GCM under a key derived from the master key; a node whose clock runs
    ahead of the writer's loads it early. Beside it Valkey keeps a digest of the value, HMAC-SHA256 under
    another key derived from the master key, so a remove with a value compares and deletes in one script
    without the value leaving the node. Each package keeps at most 1,000 entries and 8 MiB; the
    entry nearest its expiry goes first. When Valkey does not answer within 1 s, the node loads on
    its own and keeps the value for at most a minute. A full Valkey counts as not answering: it
    refuses every read and write of the cache whole, so it also loses the hits on the values it
    holds. The cache's client has 16 connections and queues at most 256 commands; a full queue fails
    the call at once.
  - Without Valkey, a node keeps the cache in memory, at most 10,000 entries and 64 MiB, dropping the
    least recently used first. Callers on the node wait for a load under way instead of starting
    their own either way.
- **Logging.** A line logged through `System.Logger`, `java.util.logging` or SLF4J on the message's
  thread while the step runs, at or above the level the node's log shows for its logger, is kept in
  the step's record: its time, level, logger, text, and the failure logged with it (class and
  message, no stack). The flow's `recording.level` keeps the lines where it keeps the step's record.
  One run of a step keeps at most 100 lines and 32 KiB of them, whole lines only, and counts the
  lines it did not keep. A line logged after the step handed its first message on, or on a thread
  the code started itself, reaches only the node's log. In a kept line every value the flow's steps
  took as a secret is replaced by its reference; the node's log gets the line as it was logged.
- **Proposed flow diagnostics.** An operator selects `error`, `debug` or `trace` for one deployed flow.
  At the start of each attempt the runtime resolves its effective level, including the expiry of a
  temporary setting. Every step in that attempt inherits it, including branches, local processes,
  adapters and mapping calls. The platform mapping step supplies the context on each call to
  `Mapping.run`; concurrent calls can share a compiled mapping. The context available to a UDF must support
  both testing a level before constructing a message and emitting a line at that level. When work
  crosses threads it carries the same context and the identity of the executing step and attempt.
  A retry resolves the flow setting again. Simultaneous flows keep independent levels.
  In a trace session, a UDF guarded by a trace-level check must emit into its mapping step's log
  even when the node logger has a higher threshold. The same UDF in a debug flow must skip that
  line. Implement this at the point of emission and retain the existing capture limits and secret
  scrubbing. Serve the result through the existing step log. The attempt must also record its
  effective level. The proposed monitoring baseline keeps the times and outcome of each executed
  step, including when extended tracing is off. While diagnostics is active, attach the captured
  lines to those rows even for steps omitted by today's recording policy. Body retention and permission to read a body
  remain explicit. This is a runtime and mapping API proposal; the current recorder uses the node
  logger threshold.
- **Testing.** The testkit's `FakeServices` gives a step under test its secrets and a cache on a fake
  clock. Every cache passes the testkit's cache contract, the Valkey one against a real Valkey.

### Mocks and contract suites

Every component ships with a mock that passes the same contract suite as the real one. The testkit
holds the suites: one for every component (delivery, stop, acknowledgement, retry, streaming of large
bodies, deadlines, message id, the settings description its endpoints pass, a fresh consumer of an
endpoint once the last one stopped, and no break while a consumer works or stops), one for polling
consumers (a party out of reach breaks the consumer and the file waits for a fresh one), and one
for blob stores.

In `rail8 test` the testkit's in-memory adapter, the mock that passes the adapter contract suite,
stands in for every scheme an adapter serves (`http`, `sftp`, `direct` and a plugin's adapters). It
runs under that adapter's description with a connection form that asks nothing, so it holds no
connection values and no target, and its receive side keeps only the places of the flow form. Its
input reads the queue its flow names: a case's send reaches the flow as a caller who presented
nothing would hand it over, and where the adapter receives in rounds, `sftp` today, the case's
`files` and `messages` wait there and the node runs its rounds at the flow's `from.schedule`. A feed
to an adapter that listens fails its case. Its connection sends to the party the endpoint's id or
the connection's key names, which answers as the case's mock says: after the `delay`, it fails the
sends `fail` names, `fail: {on, code}` with a retry condition of the adapter that the step's
`retryOn` decides, or replies with the `reply` fixture; without one it echoes, taking the message one
way, or, where the adapter's sends are answered, replying with the request. A `reply` on a send side
that is taken one way fails the send, as the real adapter could not reply. A call to another flow of
the package or of a dependency runs that flow on the real `direct` component, unless the case's mocks
name its endpoint or its key (`direct:<address>`): then the stand-in answers. For a scheme of a plugin's legacy component, the
`mock` component stands in, replying from fixtures with a delay, a failure or a file to poll; a
deployed node refuses it.

**Planned**
- Plugins for custom mapping code and custom services, and a plugin that replaces a shipped
  component or step.
- A deferred acknowledgement in the adapter contract: system and application acknowledgements as
  in SAP XI.
- Custom code sends through a connection (#443).
- The adapter contract describes two forms for each direction it serves: the connection's and the
  settings in the flow. Every label and help text it declares has a key, so that the UI shows it in
  the user's language (#443, #446).
- An adapter says which kinds of caller credential it reads (`Component.reads()`) and hands over
  what a caller presented before it reads the body (`Entry.enter`). The node's HTTP port reads the
  common kinds for every adapter on it and writes the answer of a refusal (`docs/WHO-MAY-SEND.md`).
- An interface (OpenAPI, WSDL, OData metadata, later an IDoc type) kept as a file of the package in a
  folder with its namespace, read from a file or from the system by the adapter and always saved to
  git. The flow editor offers its operations, the mapping editor takes the structures of request and
  reply, and an ABAP proxy is generated from its name and namespace.
- Priority: the core and the contracts first, then HTTP inbound and outbound.
- HTTPS on the node's HTTP port, from a certificate and key the node is given. Until then a caller's
  credential is taken only on loopback, from a trusted proxy, or with `RAIL8_HTTP_TLS=off`.
- The full URL on the node's HTTP port of an HTTP sender's path: `GET /admin/components` serves each
  component's prefix. Where it is shown is settled by #443, since the sender holds only a path.

## 6. Several nodes and failures

Nodes share one Postgres. Each node renews a lease in the `nodes` table every 5 s (30 s long). A
node that cannot renew stops its own sends and completions after half a lease (it fences itself),
so it cannot act after others think it dead. A node replaced by a newer start of the same id stops.

- **Work rows** of a node that died may be claimed by another node, but only rows whose body is in
  the claiming node's own journal. A row whose body is in the dead node's journal waits until that
  node comes back. Its messages are delayed, not lost.
- **Reading another node's body.** Nodes talk over a peer link (TCP, port 8083), authenticated with a
  key derived from the master key. A node reads a record from a live node's journal and checks it
  itself. A body on a dead node cannot be read until the node returns. If the node's disk is lost,
  its bodies are lost, and an operator must accept the loss before the work can move on.
- **Inputs that receive on one node at a time.** A lasting connection (an adapter's `CONNECTION`
  input) and a legacy component that polls run only on the node that holds the input's place
  in the `inputs` table, so one file or one message is read by one node. Every 5 s each node asks for
  the places its flows claim; a free place is granted to one node, and stays with it until that node
  releases it. The holding has no lifetime of its own: a node that drains keeps it however long the
  drain takes. The node's consumer is built and started only once a tick granted the place, and it
  takes a message only while its gate is open: its generation was not given up, and the node's fence
  is open (the fence is read on the node's monotonic clock, so a wall clock stepped back never opens
  it again). A start, a break and a stop each close the gate, stop the consumer once its start settled,
  and release the holding once that stop settled. A start is bounded by `RAIL8_STOP_DEADLINE`; one
  that does not settle by then keeps the holding with its gate closed, so no node receives on the
  input until it settles: an ERROR and the flow's restart cause name the node, and say that
  restarting it frees the input. A node whose lease ended loses its holdings once a live peer
  releases it, or once it joins again; the next holder first waits out the old holder's fence on its
  own monotonic clock. A new generation of a flow (a
  redeploy, a changed place, a source moved to another flow) claims its place only once the deploy
  record that made it committed and no older generation of the flow holds a place, so the old reader
  drains and releases first. An input that listens (`LISTENS`, `http`) runs on every node, and its new
  generation waits behind the same barrier. The node that deploys reads that barrier on its deploy
  lock's own connection, inside the deploy, with the same statement the other nodes read through the
  work pool, so a deploy never waits for a pool connection that its own transaction holds.
- **Inputs in rounds** (an adapter's `ROUNDS` input, with the flow's `from.schedule`). The place is
  held for one round at a time, not between rounds: a node's queue claims the place when its next
  round is due by the row's slots, and the grant hands the round with it. The node builds the part once
  per generation, and for each grant runs one round on a virtual thread with its window open; the
  input takes an arrival only while the round runs, its window is open, the holding is held and the
  fence is open. The window closes at the first of 10 minutes after the round's start, the start of
  the generation's stop, or the fence closing. A body already streaming in when it closes still
  reaches the flow, and the round ends once each delivery counted from its first check has its `Ack`;
  an arrival never delivered lapses with its round. The node then releases the holding with the
  round's result: a round cut by the 10 minutes continues at once, one that threw is retried after
  1, 2, 4, 8, 16 and then 30 s by the failures in a row, and any other waits for its next slot. A
  stop closes the window, waits for the round, releases its holding and then stops the part once. A
  round that has not returned one minute after its window closed logs an ERROR naming the node, and
  keeps the input held until it returns or the node restarts; the round is never interrupted. Each
  round logs DEBUG at its start, and at its end INFO when it found messages or failed, WARNING for the
  first failure in a row, DEBUG otherwise. A node that runs alone (dev, tools) runs rounds by the
  schedule its flows give, from the first claim of each schedule on.
  Measured cost of 100 inputs at `every: 1s` on 3 nodes (`bench/RESULTS.md`, Postgres 18.6 as the
  image ships it, 4 vCPU): 100 rounds a second, from 3 ticks a second (one per node, each claiming
  all 100 places, tick p50 5.3 ms, p99 13–18 ms) and 100 releases a second (p50 0.7 ms, p99 1.6 ms):
  about 103 commits, 200 row updates (all of them HOT) and 45 KB of WAL a second, and 2–4 % of one
  core of the Postgres server. Per message there is no statement: the checks are in memory.
- **Deploys** (part 4). One deploy or undeploy at a time per pool, under a Postgres advisory lock that
  a dead node frees with its connection. Every node follows the records every 5 s and writes what it
  runs, which any node answers for the pool; a node whose lease ended drops out of that answer. A removed
  at-least-once flow stops taking messages on every node, and its items run on each node's drain of
  it. A node that dies while a flow drains builds the drain again from the flow's mark once it
  restarts, and runs what the flow left in the work queue.
- **Second copy.** The receiving side of a copy of journal segments on another node exists, the
  sending side does not, and the setting `RAIL8_JOURNAL_COPIES` is read but has no effect. Every
  node warns at start that it keeps one copy.

**Planned**
- A `gone` row is deleted once nothing holds it: until then a flow whose old place had a forced handoff
  waits out that fence again at each new generation's start.
- Level 1, as today: one copy of a body on the node's disk; when the node returns, its messages go on.
- Level 2, only after it is measured: a second copy on another node before the sender gets its answer.
  Without a reachable second node the node keeps accepting and warns. Takeover of a dead node's
  messages, and restoring missing copies.
- What Rail8 promises parties about a second delivery when a node dies.

## 7. Mapping

The mapping engine is in `mapping/`, a project of its own in the same repository. It reads source
and target structures from XSD, WSDL and JSON Schema, and a mapping saved as one JSON file. A
mapping is compiled into a tree of executable nodes and interpreted; it can also be exported as XSLT.
Its semantics follow SAP PO message mappings (queues and contexts, the standard functions). The
UI's mapping studio works over the mappings of a working folder, through the node's mapping module;
a corpus of 251 mappings with expected outputs, including runs observed on PO and CPI, tests it.

The `mapping` step runs a mapping in a flow, through the engine's embedding API.

### The embedding API

The module `mapping/engine/embed` (`dev.rail8.mapping:rail8-mapping-embed`, JPMS
`dev.rail8.mapping.embed`) is the engine's embedding API: the one engine package with a compatibility
promise. It requires `dev.rail8.mapping.api` without `transitive`, exports only its own package, and
its signatures use JDK types and its own.

```java
public final class Mapping {                  // immutable; any number of concurrent runs
  public static Mapping compile(byte[] model, BundleFiles files) throws MappingRefusedException;
  public String mediaType();                  // "application/xml" while the engine writes XML only
  public byte[] run(byte[] input, long maxOutputBytes, OffsetDateTime now)
      throws RunFailure, InterruptedException;
}
@FunctionalInterface public interface BundleFiles {   // the only way compile reads a schema file
  byte[] read(BundleReference reference) throws IOException;
}
public sealed interface BundleReference {     // the engine parses the two spellings of a reference
  String spelling();                          // as the mapping file writes it
  record Relative(String path) implements BundleReference {    // ../structures/a.xsd, as written
    public String spelling() { return path; }
  }
  record Packaged(String spelling, String name, String version, String path)   // common@1.4.0:/a.xsd,
      implements BundleReference {}                                            //   path "a.xsd"
}
public final class MappingRefusedException extends Exception {
  public record Problem(String code, String at, String message) {}
  public List<Problem> problems();            // at least one, in the engine's diagnostic order
}
public final class RunFailure extends Exception {
  public enum Reason { MALFORMED_INPUT, DATA_ERROR, OUTPUT_TOO_LARGE }   // reasons may be added
  public Reason reason();
  public Optional<String> code();             // DATA_ERROR: po:MINOCCURS, err:FORG0001, ...
  public Optional<String> authoringId();      // DATA_ERROR: the target field mapping or function box
}
```

- `compile` compiles as a deploy does, optimised and untraced: load, both structures, the
  fingerprint check, lowering. It calls `files` on the calling thread, once for each reference a
  schema bundle lists (the source's first), and for nothing else. It refuses with every problem of
  the first stage that refuses: bytes that are no JSON (`malformed-json`), the model's own checks, a
  missing structure, a schema load error (an `IOException` from `files` is `schema-unreadable` at
  that reference), `fingerprint-mismatch`, the checks against both structures, and every UDF box
  the mapping reaches (`unsupported-box-kind`). An unchecked exception from `files` passes through
  unchanged, so the host's own refusal keeps its words. A problem's `at` is a JSON pointer into the
  mapping file (`""` is the file itself), an authoring id, or a schema file's `file:line:column`.
- `run` reads all of `input` (XML without a DOCTYPE, or JSON, as the source structure says) before
  it writes, and returns the whole output or throws, never part of it. `now` is the time every date
  function sees, and its offset is the run's time zone; a run reads no clock and no file. Output
  above `maxOutputBytes` (at least 1) stops the run with `OUTPUT_TOO_LARGE`. An interrupt ends it
  with `InterruptedException`, the thread's interrupt status cleared. Anything else it throws is an
  engine bug.
- Memory: the host holds the input, the output is at most `maxOutputBytes`, and the engine's working
  memory grows with the input and the mapping, with no limit of its own until one is measured.
- A new `Reason` breaks hosts on purpose: a host maps reasons with a `switch` expression that has no
  `default`, so a recompiled host does not compile and an old one fails with `MatchException`, which
  is retried.
- The contract suite is the tests of `Mapping` in `engine/embed`, so a later bytecode tier behind
  `Mapping.compile` passes the same tests. There is no mock: the engine is code in the process, not a
  way out of it.

### The mapping step

The step module `platform/steps/mapping` (`dev.rail8:rail8-step-mapping`) registers the step type
`mapping`. It depends on `rail8-api`, `rail8-mapping-embed` and `rail8-mapping-studio`, and it is the
only platform module that depends on the mapping, and only on `dev.rail8.mapping.embed` and
`dev.rail8.mapping.studio`; an architecture test checks both.
The node and the command line ship it. Every CI job and documented command builds the platform from
the repository's root with `./mvnw`, where `-am` builds the engine's `embed` module and the engine
modules under it from the same commit, in the same build.

```yaml
steps:
  - { type: mapping, id: a00009, mapping: mappings/order-to-invoice.mapping.json }   # or <dependency>:<path>
```

- Options: `{"type":"object","required":["mapping"],"additionalProperties":false,"properties":
  {"mapping":{"type":"string","minLength":1}}}`. `mapping` is a path from the package root or
  `<dependency>:<path>`, read with `StepResources.file`. The step reads the whole body.
- A mapping is a file of the package that a step names, as a stylesheet is; it has no `kind`. The
  studio's layout is the convention: `mappings/<name>.mapping.json`, its schemas in `structures/`.
- The mapping file keeps the engine's spelling of its references. A `Relative` reference's `path`
  resolves against the mapping file through `StepResources.resolve`, inside the package or
  dependency that holds the mapping. A `Packaged` reference is a build error naming the step and
  the reference.
- The flow's hash covers the mapping file and every schema file it read, since both are read
  through `StepResources`. The engine's version is not in it, as Saxon's is not. A refusal, a
  fingerprint mismatch and a file outside the package are build errors naming the step, at deploy,
  in `rail8 validate` and in `rail8 test` alike.
- A run sees the node's injected clock: its time, and its zone as the run's time zone.
- A run writes its output to the blob store under the flow's body limit, with `content-type` from
  `mediaType()`. Its faults: `MALFORMED_INPUT` is MALFORMED; `OUTPUT_TOO_LARGE` is INVALID, as a body
  over the limit is; `DATA_ERROR` is INTERNAL and retried, because a data error need not come from the
  input (a box with a bad constant fails every message); an interrupt is rethrown with the flag
  restored, so the worker leaves the item to its lease.
- The module brings the studio's operations as admin services, from `mapping/studio`
  (`rail8-mapping-studio`, Jackson and no Quarkus), at `/admin/modules/mapping/`: `GET catalogue`,
  and `POST canonical`, `create`, `structure`, `compile`, `test` and `refresh`. A `POST` body is
  `{"request","files","escaping"}`: the browser's request in base64, the schema files it reads by
  reference, also in base64, and the references that leave the workspace; `canonical` adds `reads`,
  `"stored"` or `"sent"`. A call that sends no `files` and reads a schema file is 409 `files-needed`
  with the `references` to send. Answers are the browser's contract, `mapping/contract/openapi.json`.
  The engine's work runs on a platform thread of its own, and a call holds its place until that
  thread has ended, also when it is interrupted. A test run sees the node's clock and its zone, stops
  after 10 seconds and writes at most 16 MiB of output; one entry of its trace keeps at most 10,000
  slots, contexts or occurrence records.

**Planned**
- A bytecode tier for speed, later.
- A point where an importer of SAP PO and CPI message mappings plugs in, with a contract of its own
  that is designed first. It runs at design time, before compile, and writes a canonical
  `*.mapping.json` and its schema files into a package. The step and the embedding API do not change
  for it, and nothing is imported at deploy time: the reviewed file in git is what runs.
- `Packaged` references in the step, once their version can be compared and the studio can refresh
  such a mapping.
- UDFs, and what a mapping may later read besides the body (headers, properties, mapping
  parameters), wait for the platform's data model. They come as additions, such as a `run` that
  takes a context.

## 8. jq

The jq engine is in `jq/`, a project of its own: a parser, a compiler to closures and a byte-level
JSON reader and writer, with a command line and tests against the real jq. Embedded use has limits by
default, among them a recursion depth of 10 000, settable through the engine's builder; the command
line uses jq's own limits. Some depth limits (JSON reading, printing, comparing) are fixed at 10 000.

The `jq` step runs it in flows. Its `filter` is a jq program written in the flow, compiled once when
the flow is built and run on each message's body, read whole as one JSON document. It must give
exactly one result, which becomes the next body as compact JSON (`application/json`). A run has the
engine's embedded limits, except two: the bytes it writes are bounded by the flow's `maxBodyBytes`,
and its recursion depth is the step's `maxRecursionDepth`, else the jq module's setting
`RAIL8_JQ_MAX_RECURSION_DEPTH` (10 000, at most 4 194 304). `rail8 validate` and `rail8 test` use
10 000. A body that is not JSON is the sender's fault; an error the filter raises, no result, a
second result or a budget run out is the flow's. The platform is built from the repository's root,
where `-am` builds the engine in the same build; the engine's own tests run in `jq-ci`.

**Planned**
- Wider jq in the step: the filter from a file, host variables, several results per message.

## 9. UI

The Rail8 web application in `ui/` uses React, Ant Design 6 and ProComponents v3. The theme
provider applies compact sizing and the light or dark algorithm to both the workspace and its dialogs.
The screen registry supplies the menu's groups. Home is an overview of the node, read through the admin API: the
messages of the last 24 hours counted by status, hour by hour, the latest failures, what the node runs, the connections
not set, the nodes of the pool (how many are up and how many have a lease that ended, and each node that runs other
packages than the pool records, with why), the held, stopped and lost work, and the certificates and tokens that end
soon; each number that a screen lists opens that screen, narrowed to it where that screen takes a focus. No screen lists
the nodes or the work yet, so their numbers open nothing. The frame is ProLayout: a header with
Quick open and the theme switch, a side menu that stays in place and collapses to its icons (Ctrl+B or Cmd+B, and by
itself below 1280 px wide), and the workspace tabs in a row of their own under the header. Each screen draws its page in
PageContainer, with a breadcrumb back to the screen that opened it; the flow editor and the mapping studio fill the
content area. `docs/UI-PATTERNS.md` describes the pages. Quick open (Ctrl+K or Cmd+K) finds screens, open tabs and, through the
finder a module registers, the flows, endpoints, mappings and tests of every package by their names or their package's; the menu has no
list per kind of artifact, each editor opening from its package's tab or from Quick open.
Opening a screen again selects its existing tab. A screen can open additional tabs and ask for confirmation when a user
closes a dirty editor. Reloading starts again with Home. While the node finds its git credentials
refused (part 4), Home and the Packages screen show a warning: a deploy fails, and a node that
restarts with an empty git cache comes up without its packages.

Each folder of `ui/src/` is a module of the UI. Its `module.tsx` names its screens and its place in the
navigation, after Home, and `main.tsx` finds every module as the build runs; the application refuses to start,
naming the files, when a `module.tsx` has the wrong shape, two modules take the same place or a screen id is
taken twice. A module may bring its own half of the development server, a Vite plugin in its `server.ts`, and
the development server restarts when that file or one it imports changes. The shell (the files directly in
`ui/src/`) and the development server import no module, and a module imports no other, which the lint checks;
what two modules share is a file directly in `ui/src/` or in `ui/server/`.

The UI shows its texts in English, German, Czech or Russian. The header's language switch, also on the login page,
changes the language at once and keeps the choice in the browser; without one the UI follows the browser's languages,
and English is the default. Every text has a key, and the texts of each module and language are a file of
`ui/locales/<language>/`, read by react-intl as ICU messages, so dates, numbers and the plural forms of Czech and
Russian follow the language; a key a language lacks shows the English text. Ant Design and ProComponents switch with
it. The frame, the login and the Users, Tokens, My tokens and Audit screens are translated, and the titles of every
screen; the other screens still show English. Names from data, the terms of `ui/locales/<language>/terms.md`, logs,
the audit's rows, files in git and the command line stay as they are.

Every refusal of the node and of the UI's server carries a stable code and the values its text names beside its
English text: `{error, code, values}`, or an RFC 9457 problem with `code` and `values` beside its `detail`. The UI
shows a refusal in the user's language by its code, from `ui/locales/<language>/refusal.json` or the words of the
module that asked, filled with its values; a code the UI does not know, or a refusal that lacks a value the text
names, shows the English text it carries. A code that no screen can cause, or whose text carries what a parser or
git said, is on one list of codes left untranslated, and a test holds that every other code has a text in every
language.

The Messages screen opens on the list of recent messages, newest first, a page at a time: each row has
the message's id, start, flow, status (completed, failed, running or cancelled), duration and business keys,
and its id opens the message in a tab of its own, as does an id typed in the list's corner. In the search
form above the list, the time range (the last 15 minutes, hour, 24 hours or 7 days, or an interval between
two dates and times in UTC, at most 31 days long, which its picker says and enforces; the last hour when it
opens), the flow and the status apply as soon as they are chosen, an interval once both its ends are; a
business key (name and value) applies with Search, which also reads the list again up to now, as Refresh
does, while an interval stays where it was chosen; Reset goes back to the last hour of every flow. Under the
list's title, a strip counts the messages
the list shows under its whole filter but the status, in each status, read from
`GET /admin/message-status-counts`; when the node counted only the newest of them, every number reads "at
least" (`≥`) and a line names how many were counted and when the oldest of them arrived. A node that ended
the count shows its refusal and no numbers, and a node without that address says that the node and the page
are of different versions. Choosing a count narrows the list to that status, and choosing it again shows
every status. The page reads the list and the counts in two requests, which the browser neither answers
from its cache nor keeps. A message's tab is a detail page: its header holds the flow, the start, the
number of attempts and the time between steps that no row shows, and at its right the state of the latest
attempt and the message's duration, the duration of the list. Below, the Timeline card draws each attempt
on a time axis of its own, like a browser's network panel: a bar per step, per wait and per run of steps not
recorded, the failed step in the colour of an error and named Failed, each row reached with the keyboard and
saying where it starts and how long it takes; the wait before a later attempt is a line between them. Then
one card per attempt shows it step by step: outcome, start, wall and CPU time, payload size and error;
The arrival times nothing and shows no wall or CPU time. Between two steps a row shows the time the message
waited when it is at least 100 µs and 1% of its duration (saved and waiting for a worker after the arrival, or
between steps), and before a later attempt always (waiting to retry). Steps run in the order of their numbers,
so a number missing between two recorded steps of an attempt is a step that ran and was not recorded: its row
says so, with the time between the recorded steps around it, and the timeline says that the flow's recording
settings left it out. A later attempt of a message that starts again from its arrival runs from step 1, so its steps
before its first recorded step ran and were not recorded: the line before it says so, as part of the time between the
attempts. Nothing else is said of the steps before an attempt's first recorded step: a message a split made starts
after its parent's step. With the flow as the node runs it now, a line names its steps after the arrival and its
recording, and which attempts ran that version when not all did; the steps not recorded by an attempt that ran it are
named, and the recording that left them out too when they run under the flow's own. A router with branches writes its row
under the way it took, so the row shows as "<router> › <way>". In an attempt that ran the flow as the node runs it now, the
steps of the ways it did not take did not run: a row names those branches as not taken by the message, never as not
recorded, across the room of the bars, and the route leaves them out. A branch with no name shows its condition cut to a
room of its own, whole when pointed at, as the flow's picture shows it. The way taken is the one under whose path the router's row is recorded, else the one a
recorded step lies in, told by the numbers of each way's steps that the flow as the node runs it gives, so two ways of one
name are told apart; when neither is recorded, a row says it is not recorded which branch the message took. The node
keeps the ways of no other version, so an attempt that ran another version (a deploy with no origin, or one before a
redeploy) still counts the steps of the ways it did not take as not recorded. Selecting a recorded
step number shows the envelope's headers, properties and payload and the lines that step logged.
The arrival records the flow input. A successful step records its first handoff, a failed step its
input, and a filtered step the envelope it returned without handing it on. The inspector labels
the recorded side. Its payload is requested on opening the payload tab, for that step and attempt,
when retained and allowed. The Payloads card also lists the recorded bodies; a kept one opens
in its row (its first MiB), read only then, and its size in the step's row opens it there too. A step of a process
the flow calls, recorded as `<call>/<step>`, shows by its own name: in the tables with "in process <call>" beneath it,
and on one line, in the route, the error above the cards and the timeline, as "<step> (in process <call>)"; the calls of
processes run inside each other are named outermost first, as "in process enrich › customer". When the
latest attempt failed, its error is shown above the cards and the header offers Restart
(`POST /admin/dlq/{id}/retry`).

A mapping of the working folder (`RAIL8_WORKSPACE`) opens from its package's Artifacts tab, or from the tab of a folder
that is no package, and from Quick open, each in a tab of its own, so that several mappings can be open at once; New
mapping above the tree of artifacts creates one, in the folder chosen in the tree. A mapping's tab is the mapping studio: it opens read-only; Edit, then Save (with `If-Match`, and a
dialog when the file changed on disk), Cancel and Check; and its tabs Overview, Signature,
Definition (the message trees, the field mappings and the expression canvas, on React Flow), Test
and Functions. Closing the tab of a mapping with unsaved changes asks first. The studio's types are
generated from its contract (`mapping/contract/openapi.json`, written by hand, `npm run gen:types`), and CI
fails when they differ from it.

The development server lists the endpoint files of a working folder (`RAIL8_WORKSPACE`, a folder of packages; files
are found by their `kind`, hidden folders, `node_modules` and `target` passed over), and each opens, from its package or
from Quick open, in a tab of its own: the endpoint's settings form, drawn from its component's forms (`GET /admin/components`), the same
for a shipped component and a plugin's. It shows the platform's tabs around the component's own, the fields that serve
the endpoint's direction and are visible, with their help texts, defaults and required marks, the environments that
override settings, under the `address` of an in endpoint of a component with an HTTP prefix a preview of the URL
senders call (the node's advertised origin, the prefix and the address, or the path alone when the node names no
origin; built from the settings shown with the node environment's overlay laid over them, labelled a preview because
the working folder is not what is deployed), and the problems the check finds, judged in the browser by the rules the deploy uses (one file of
cases runs against both). A component that describes nothing, and a field type the form does not know, get a raw JSON
editor. The form opens read-only; Edit, Cancel, Check and Save as in the mapping studio. Save sends only `config`, with
`If-Match`, and the development server rewrites only the lines of the settings that changed, keeping comments and
order, through a temporary file, and refuses (writing nothing) a file whose `config` it cannot edit line by line or that
would not read back as sent. With `RAIL8_READ_ONLY=true`, as on a server, the files are shown and every save is refused.
Without the description the form shows the file's settings read-only and says why. The UI never changes the running
node: an edited package is deployed as any other.

A flow file of the working folder (`*.yaml` and `*.yml` of the kind `flow`), in the same UI module, opens from its
package or from Quick open in a tab of its own as a picture. The development server answers a flow
file with its text, its `ETag` and its context: the endpoints of its package (the nearest folder holding
`package.yaml`) and the flows of the working folder with the `direct` address each one serves; it shares the walk, the
path check and the `ETag` with the endpoint files. The browser reads the text with the `yaml` library and draws it in
its own block layout, which keeps the file's order and gives the same picture for the same file: where messages arrive,
the steps of each list (the flow's own and each process in its own lane), the fork of a `to` by prop
into its endpoints, a filter's end, a frame around what a split repeats, a call of another flow beside the `to` that
makes it, and an end at the end of every list. Where messages arrive shows a `direct` address, or for an endpoint of a
component with an HTTP prefix the same preview of the URL senders call as its form. Node ids are the paths of what they draw. It finds the problems the
node would refuse the flow for (step ids and names, process calls and their nesting, judged by one file of cases that the
node's tests run too), references to endpoints and processes, and what the browser would read otherwise than the node,
and locks the parts of the file an editor could not change line by line. React Flow draws the steps inside a collapsible
flow frame and shows calling and receiving endpoints outside it. Choosing a node opens its settings below the canvas:
the built-in steps as the UI describes them, a module's or plugin's from its `configSchema` (`GET /admin/steps`), the
platform's keys on a "Step" tab, an endpoint in its component's form, and the flow's own settings when nothing is
chosen. The properties panel can be resized, minimized and maximized. A file that cannot be drawn shows its diagnostics.

The picture opens read-only; Edit, Cancel, Check and Save as in the endpoint form. The working copy is the file's text,
and each change is a new text: `edit(text, ...ops)` adds, replaces, removes and moves values by their paths, splicing
only the text of what changes in the style of what stands around it (a step with the comments above it, a mapping key by
key, a plain value only where YAML 1.1 and 1.2 read it alike, text of several lines as a block), and refuses, with the
reason and changing nothing, an operation on a locked part of the file, one that would leave a list of steps empty, or a
result that does not read back as the value patched with its keys in order. Functions build the operations of the
screen: adding a step with its keys in order and a free default name, moving and deleting a step, and setting a field,
where emptying an optional one removes its key. The action on an edge adds a step there; the properties panel moves and deletes
the step chosen and edits the fields of its forms that hold one value, with the canvas's keys (Delete, the arrows, undo)
while it has the focus. Undo keeps the last 100 texts, and the selection follows its step through every change. The
problems are found again after every change and do not block Save. A flow whose `schemaVersion` is not 1, or whose list
of steps is written on one line, opens read-only and says why. Save sends `{text}` with `If-Match`; the development
server reads the text as the browser does, refuses one that is not a flow (422), a stale version (412, compared again
just before the file is replaced), a missing `If-Match` (428), a file over 1 MiB (413) and every save with
`RAIL8_READ_ONLY=true` (403), writes nothing when the text is unchanged, and otherwise replaces the file through a
temporary file, one save at a time.

`npm run dev` runs the UI in development, and `bin/rail8-ui` outside it. In development the Vite server, on localhost:5173,
passes the UI's `/admin` requests on to the node (`RAIL8_ADMIN_URL`, default
`http://127.0.0.1:8081`), as the node answers no browser: it takes from its own pages
(`Sec-Fetch-Site: same-origin`, an `Origin` from its fixed list) only a closed table of methods and
routes, GET and POST under `/admin` but the node's sessions, DELETE of a secret and of a package, each POST's body
within the node's own limit of its route (64 KiB for a route the table does not name), drops every header but
`Accept` and `Content-Type`, and adds the token from `RAIL8_ADMIN_TOKEN` itself, so the browser
never holds it. It does not start for a plain `http://` URL to a host other than loopback unless
`RAIL8_ADMIN_TLS=off`; for `https://` it trusts Node's default CA list, or only the certificates of
`RAIL8_ADMIN_CA`. The mapping studio's `/api` requests are answered by the development server itself: it lists the
`*.mapping.json` files of the working folder without the node, and asks the node's mapping module
(`/admin/modules/mapping/*`, with the same token) to read, check, create, compile, test and refresh a mapping, sending
the files of its bundles that the node asks for: those inside the mapping's package (the nearest folder holding
`package.yaml`), or else inside the working folder. It writes a save or a create in the form the node gives back, one
at a time, through a temporary file; a node that is down or slower than 30 s is answered 502. Its writes take the same same-origin rule.
The endpoint forms' `/files/endpoints` and the flow screen's `/files/flows` requests are answered by the development
server too, all of them under that rule. Every save and create of the three editors takes the working folder's lock for
its write. The development server makes this lock once for its process, so a restart keeps it, and shares it among
the halves of every module, for the git writes to take as well. Under the lock, each save resolves its path again and
compares the file once more with what its `If-Match` names, just before the rename. A file that changed meanwhile, was
removed or is now another file is never overwritten. At most 9 writes are under way, one holding the lock and 8
waiting, counted from each write's arrival, and one more is refused with 503.

Outside development `bin/rail8-ui` serves the UI (`docs/UI-SERVER.md`): `ui/server/serve.ts`, which `npm run build`
compiles to `ui/server-build`, run by Node with no npm package, under Node's permission model with reads only. Its
configuration is its environment, read once: one HTTPS origin (`RAIL8_UI_ORIGIN`), its listener with its own certificate,
plain HTTP on loopback for a proxy on the same machine, or `RAIL8_UI_TLS=off` for a proxy elsewhere, and the node by
`RAIL8_ADMIN_URL`. With its own certificate it may also listen on `RAIL8_UI_REDIRECT_PORT` over plain HTTP,
answering `GET` and `HEAD` with 308 to the same path on the origin and every other method with 405; that listener reads
nothing of a request but its method and target, and calls nothing. It runs in session mode only, with the cookie `__Host-rail8-session`, and refuses to start with a
token, a working folder, a Node flag or a `NODE_` variable off its lists. It answers `/live`; `/session` and
`/session/end` as the development server does; `/admin` through the same gate and proxy, sending every call with the
caller's own session to the node's origin and nowhere else, only for a path that resolves under `/admin`, and following
no redirect; and the screens' files from memory, read at the start, `/` being `index.html`; a text file of at least
512 bytes is also held in Brotli and gzip, compressed once at the start, and sent in the coding the browser's
`Accept-Encoding` names, with `Vary: Accept-Encoding` and an `ETag` of that form. No other answer is compressed. `/git`, `/files` and `/api`
are 404 `no-working-folder`, and the page reads that as no working folder. A target that is not the URL parser's own
writing of itself is 400 `bad-path`. Every answer carries `nosniff`, `no-referrer`, a same-origin resource policy and a
policy that lets nothing run, except the page, whose policy runs scripts and sends requests to its own origin alone and
takes styles, images and fonts from it too, with inline styles, `data:` fonts and `data:` and `blob:` images. Every limit is a constant: 1,024 connections, a head of 16 KiB in 10 s, a request in 30 s, two pools of calls to
the node (16 for logins, 64 for the rest; a call waits 2 s for a place, then 503 `busy`), 16 MiB of large bodies held
at once, read only after the node confirms the session, and 10 s for a call of the session routes and 660 s for one
through the proxy (504 `node-timeout`). A failed call is answered 502 without the node's address or the failure's text,
and logged with the node's host and the error's code. It keeps no state, so instances are interchangeable and a restart
logs nobody out.

The Users screen lists every user of the node with their kind, roles, block, live sessions and tokens, and who granted
each role and how, never a secret. An administrator logged in creates a person, whose first password shows once, or a
technical account, changes roles by difference, blocks and unblocks a user, resets a person's password and ends a user's
sessions. What the caller may not do is disabled with the reason `GET /admin/me` gives; a change the node refuses, such
as one that would leave no administrator, shows the node's reason in the user's language. A role a user gives themselves is marked as their
own, and while the node holds the emergency key the screen says to unset it. There an administrator also issues a
technical account's tokens and revokes any user's token. The Tokens screen shows the installation's ceiling of a token's
life, which an administrator changes, and every user's tokens that expire within 14 days. On My tokens a person lists
and revokes their own tokens, and issues one with the password asked again. A token issued in the UI shows once, to copy.
The Audit screen lists the whole audit, newest first, with each row's actor, how they proved who they are and the id of
their session or token, narrowed by user, action and time. Export CSV saves every row the filters keep, read page by
page, as a UTF-8 file with every column, up to 100,000 rows; a longer list asks for a narrower time.

The Parties and Systems screens, under Configure, show what `GET /admin/systems` answers. It lists the
systems and connections the recorded uses name; to a caller who may read the configuration (`config.read`) it also lists
every other system, connection and party the configuration holds, and to the shared token and the open loopback API
only what the uses name. Every object comes by its name, a system with its party's name, and every use by its flow's
and package's titles. Systems lists each system with its party, name, instance name and description, sorted by
party and name, and searched by name, party, instance name and description; a system or connection the configuration
does not hold shows as not set, with the flows that use it. A system opens as a tab with its connections, each with its
type (the adapter) and its state there (set, mocked, stopped or missing), never a value, and opens to its whole
description. Where used, on a system or a connection, opens a table of the flows that can reach it, by title, and how:
as the flow's sender or at a step. Each use names the repository its package was deployed from, so the package, the
flow and the use link to the package's tab, the flow's tab and the flow at that step chosen, where the working folder
holds that package's clone and the flow's file and the caller may open them; else they are plain text. Parties lists each party by name with its description and its systems. No screen
shows a key. A party administrator creates a party on Parties, and renames and describes one. A connection
administrator renames and describes a system or a connection on the system's tab, and moves a system to another party,
chosen by name, or to none, while no deployed flow uses it; otherwise the dialog names those flows by their titles. A
system or connection that a deployed flow uses and the environment lacks is created there from its name, and a system's
instance name; a connection's settings come later. The node makes each key from the name.

The UI's end-to-end scenarios (`ui/e2e/`, Playwright) run nightly: the 20,128-field tree scrolled
over a fake mapping service on a development-only page, and the `@stack` scenarios against the
development server, the UI's server started by `bin/rail8-ui` over HTTPS, and the quickstart's node in Docker. The admin API answers JSON and refuses browsers. `site/` is the project's
public web page.

**Planned**
- A Packages screen over git (`docs/PACKAGES-AND-GIT.md`): each package of the working folder with its artifacts, its
  changes since the last commit read by meaning (a flow as its picture, a mapping by its target fields), a commit, the
  commit the node runs, a deploy of a commit with its check first, the lock of its dependencies, the packages the node
  runs that pin it, and push and pull, through the author's own git in the development server.
- The UI has three parts: Design (what is in git), Configure (what an environment holds) and Monitor.
  The Systems screen under Configure replaces the endpoint form and gains editing: the
  settings of a connection are one form with its secrets, a change is saved as a draft and activated,
  every object has its history, and the screen shows which nodes have a change. The UI uses the admin
  API and nothing else. The secret store and the configuration of an environment are the two places
  where the UI changes a running system.
- Helper actions on a field of a connection's settings form. No screens of a plugin's own.
- Editing system files on a shared server, written to git with an author, with deploy from git and
  sign-in.
- The UI in English, German, Czech and Russian, with language packs of data only (#446).
- Writing a view of a payload (how a body is shown), later and simply.
- Editing flow files in their tab: Edit, Check and Save, as the mapping studio does.

## 10. Operations

### What is recorded

Each flow sets `recording: {level, payload}`, and a step may override it:

- `level`: `all` (every step), `ends` (arrival, the last step, the decision of a router with
  branches and every step that did not end well), `errors`, or `off`. A router's decision is
  recorded at `all` and `ends`, since after its way joins nothing else says which way the message
  took; at `errors` only when it fails; never at `off`; the router's own `recording` can lower it.
- `payload`: `keep` (the body after each recorded step) or `metadata-only`.

An `at-least-once` flow always records the arrival with its body, because a retry starts from it. A
run's records are written in groups, after the bodies they refer to are durable.

### Logs, metrics, health

- The code logs through `java.lang.System.Logger`; there is no logging configuration of its own.
  SLF4J, which Netty and MINA SSHD use, logs through `java.util.logging` too
  (`slf4j-jdk14`); the node has Vert.x log to `java.util.logging` straight, so that its lines name
  their own logger. The lines a step's code logs are also kept in its record (§5).
- There is no metrics endpoint. Each record has wall and CPU time per step, and an optional CPU
  sampler (`RAIL8_CPU_SAMPLING`) reports CPU by step.
- `/live`, `/ready` and `/health` (Postgres, deployments, journal) answer without a token. The
  deployments check is DEGRADED while a package or a flow is listed `FAILED` or a flow is
  `RESTARTING`, and never DOWN: `/health` answers 200 and the node stays ready. A package that cannot
  be restored at start is listed `FAILED` with its reason until a deploy of it replaces it.
- `/health` also carries `git`: `{"credentials": "WORKING" | "REFUSED" | "UNREACHABLE" | null,
  "checkedAt"}`, the node's last check of its git credentials (part 4), null before the first. It is
  outside `checks`: refused credentials never change the status, a 503 or `/ready`.

### Admin API

On `127.0.0.1:8081` by default; without `RAIL8_ADMIN_TOKEN` it may only listen on loopback. Every
`/admin` request but the login carries `Authorization: Bearer <credential>`: a user's session or
named token, or the emergency key. The rules are those of `docs/USERS-AND-ROLES.md`:

- Every answer of the port, refusals and `/live` among them, says who answers: `Rail8-Installation`
  (the installation's name), `Rail8-Node` (the node's id in the pool) and `Rail8-Admin-Contract`
  (an integer, raised when a route changes so that an older caller no longer fits; a node keeps
  answering the previous number's callers for one release). The number is 1.
- A caller may name the installation it means in `Rail8-Installation`. A request that carries
  another name, in any copy of the header, is 421 `other-installation` before its credential, its
  body or its path is read, the login included. A request that names none is served as before.

- With `RAIL8_ADMIN_TLS_CERT` and `RAIL8_ADMIN_TLS_KEY`, absolute paths of PEM files (each at most
  64 KiB, read once at the start), the port serves HTTPS only: the certificate file holds the
  server's certificate first, then its chain in order, and the key, PKCS#8, PKCS#1 or SEC1 without a
  password, must be the first certificate's. A refused file names the variable and the path, never
  the content. `/live`, `/ready` and `/health` are then HTTPS too, and so is a probe of them (scheme
  HTTPS in Kubernetes). From 14 days before the certificate's `notAfter`, and after it, `/health`
  lists a notice naming `RAIL8_ADMIN_TLS_CERT`, its path, the certificate's subject and its
  `notAfter`; it is judged on each request by the node's clock. A new certificate takes a restart.
- On a bind other than loopback without a certificate, the node starts with a WARNING and answers
  403 `tls-required` to every login, every session and every named token, before the login's body
  is read; the emergency key and the shared token go on. `RAIL8_ADMIN_TLS=off` states that the
  network to the port is protected another way: logins, sessions and named tokens are taken, and
  the node logs a WARNING of its
  own at the start. `off` with a certificate, or any other value, refuses the start.

- A user is a person or a technical account and holds roles: `administrator`, `developer`,
  `operator`, `message-bodies`, `secret-administrator`, `connection-administrator` and
  `party-administrator`. Every route is mounted with its action,
  and a caller passes when a role it holds grants it; else 403 `{error, code, values, needs}`, `needs`
  the roles that would. A 401 is `{error, code, values}` and carries `WWW-Authenticate: Bearer`.
- Every refusal carries `error`, its English text for logs and the command line, `code`, and
  `values`, the raw values its text names as strings and numbers (`{}` when it names none). The
  codes are kebab-case, listed once in `RefusalCode`, and never renamed once shipped; the UI shows
  a refusal in the user's language by its code. An RFC 9457 problem carries them too, its `code`
  the last part of its `type`, except the 401 and 403 of a module's routes, whose `type` is
  `unauthenticated` or `forbidden` and whose `code` names the refusal (`not-allowed`,
  `session-required`). The OpenAPI contracts name the codes.
- A text a screen shows with human names is a phrase: `{namespace, scheme?, code, template, values,
  refs, cause?}`. `namespace` is `component`, `platform` or `check`; `scheme` is the adapter a
  component's phrase came out of, stamped where the node calls the adapter's build, start or send.
  A reference is `{kind, key | keys, field?, scheme?, form?}`, a key and never a name or a setting's
  value; a setting or choice names its adapter and form once the node knows them. A check problem
  is `{path, code, message, text, values, refs}`, `text` its phrase's code. A refusal a phrased
  failure caused adds `cause`, scrubbed, its quotes dropped, and an answer that carries references
  adds `names`: by `setting:<scheme>:<form>:<field>` the label and its key, by
  `choice:<scheme>:<form>:<field>:<value>` the choice's label and its key too, and by
  `connection:`, `system:`, `party:`, `flow:` or `package:` and the key `{name}`, which is null
  until the configuration keeps names. A copy of a failure scrubbed of a flow's secrets keeps its
  phrase, scrubbed, and its stamp. `FailureCode` lists the platform's failure codes: one
  `cannot-serve-<reason>` for each reason a connection cannot serve a send, and one for each
  reason a run or a built-in step fails. The HTTP, SFTP and Direct adapters say their failures as
  their own phrases, each declared on their description. Each English is the text the failure had
  before it carried a phrase.
- A login, `POST /admin/sessions {name, password}`, gives a session of 12 hours that ends after 2
  hours without a request, at its logout, at a block of its user, at a reset of the password, at the
  user's own password change (the other sessions) and at an administrator's end of the user's
  sessions. A user has at most 10; the eleventh login ends the oldest. Roles are read with every
  request, so a change holds at the next one, on every node.
- The failed logins of a name are free 5 times, then each waits twice as long as the one before, up
  to 5 minutes: 429 with `Retry-After`. Passwords, 12 characters at least, are hashed with Argon2id,
  two at once on a node (503 `busy` beyond). A new user and a reset password get a first password the
  node generates, valid 7 days, which may only read itself, change the password and log out.
- A named token, `rail8t_…`, is shown once and kept as its fingerprint. A person issues their own in
  a session, the password asked again and counted as a login; an administrator logged in issues a
  technical account's. A user holds at most 20 live, each named, and each expires: 90 days by default,
  at most the installation's ceiling of 1 to 365 days. Lowering the ceiling shortens every unrevoked
  token longer than it, expired by the node's clock or not, so a node whose clock lags refuses it
  too; raising it lengthens none. Each node judges an expiry by its own clock. A token carries its
  user's roles but never does what needs a person logged in (403 `session-required`): it changes no
  account. A revoke holds on every node at the next request. A token answers 401 `token-expired`
  until retention deletes its row, `RAIL8_AUDIT_MAX_AGE` after its stored expiry, and
  `unknown-credential` after. A path that the audit or the log records keeps a pasted credential's
  id but not its secret (`rail8t_<id>_***`).
- `RAIL8_ADMIN_TOKEN` of the form `rail8k_…` (`rail8 key new`) is the emergency key: it reads and
  makes users, gives and takes the administrator role, blocks, resets passwords, ends sessions, reads
  and revokes tokens, and nothing else. Each use is written to the audit before anything runs, a use refused or of no route
  too, or the answer is 503.
- During the bridge, until the marker `admin_bridge` closes, a token of another form is the shared
  token of before: it may do what existed before users and what the key may, the audit naming the
  actor of the `X-Rail8-Actor` header (`unknown` without it). Without a token, the API on loopback
  may do what existed before users.
- A message's body needs the role `message-bodies`, and each view is in the audit before any byte is
  sent, or the answer is 503.

| Route | Purpose |
| --- | --- |
| `GET /admin/messages?from=…&to=…` | the list of recent messages, newest first, narrowed by `flow`, `status`, `key` and `step` |
| `GET /admin/message-status-counts?from=…&to=…` | how many rows the list shows for `flow`, `key` and `step` are completed, failed, running and cancelled, with `since`: null when every number is exact, else the arrival of the oldest row counted |
| `GET /admin/messages?key=…` | find messages by business key, each as `{id, flow}` |
| `GET /admin/messages?flow=…&step=…` | find a flow's messages that passed the step of a path, newest first, each as `{id, flow}` |
| `GET /admin/messages/{id}` | a message's steps with their times, each with its `path` and `labels` (part 4), and the lines their code logged; `flowTitle` and `packageTitle`, the titles of its flow and package as this node runs them, null when it runs no such flow; `connections`, each connection a step sent through by its name, its system's and its party's; `runs`, the flow as this node runs it now (its package version, commit, delivery and recording, each step's number, path, labels and recording, and for a router with branches its `ways`, each with its path, labels and the numbers of its steps, `first` to `end - 1`) with the message's attempts recorded under that package version and commit, null when the flow is not deployed here; and `attemptsStartAt`: `arrival`, as every later attempt runs the message again from its arrival, or `split` for a child a split made, which its parent's later attempt makes again |
| `GET /admin/messages/{id}/steps/{n}/body` | the body after step `n` |
| `GET /admin/messages/{id}/audit` | who retried, cancelled or viewed the body of a message, and how, newest first |
| `GET /admin/audit?user=…&action=…&from=…&to=…` | the whole audit (administrator), newest first, 50 rows a page by default and 500 at most, narrowed by a user's name, an action and a time (`from` included, `to` left out) |
| `GET /admin/dlq`, `POST /admin/dlq/{id}/retry`, `POST /admin/dlq/{id}/cancel` | failed messages, each naming the step it failed at as a message's steps do, running one again, ending one |
| `POST /admin/messages/{id}/cancel` | cancelling a message that has not ended |
| `GET /admin/work/stopped` | keys of ordered flows stopped behind a failed message |
| `GET /admin/work/held`, `POST /admin/work/{seq}/release` | held items |
| `GET /admin/work/lost`, `POST /admin/work/{seq}/discard` | items whose body was lost |
| `GET /admin/work/counts` | how many items the held, stopped and lost lists hold, each counted up to 10 000 on its partial index of `work`, with whether there are more |
| `POST /admin/deploy`, `DELETE /admin/packages/{name}`; `GET /admin/packages`, `GET /admin/flows` | deploy a commit over the state it expects (`?check=true`: check it only), undeploy over the state it expects (`?expect=`), what runs (each flow with its title and its package's; a `RESTARTING` flow with its failures, next attempt and cause) |
| `GET /admin/pool/packages` | the pool's records and what each node of the pool runs |
| `GET /admin/nodes` | each node of the pool, `up` while its lease holds or `lease-ended` once it ended unreleased (it has fenced itself), and the packages a node that is up runs other than the pool's records, with why its install was refused; a node that left is not listed |
| `GET /admin/targets`, `GET /admin/flows/{flow}/cpu` | limits per target system, CPU by step |
| `GET /admin/components` | the components the node serves, each adapter's English `title` and the key of its translations, `titleKey` (both null for an adapter without a title and for a legacy component), their forms (format 2), and the exchange each adapter receives (`receiveExchange`: `oneWay`, `requestReply`, `both`, or null), which decides the delivery modes a flow on it may use, and how it receives (`receiveMode`: `listens`, `connection`, `rounds`, or null), which decides whether a flow on it gives a schedule, and the retry conditions a send step of it may list (`retryOn`: each with its `name`, `label`, `labelKey`, whether it is `coded`, its `min` and `max`, whether it is on the default list, `byDefault`, and its `defaultCodes`; empty for an adapter that offers none and a legacy component); read by whoever may read the deployment or what it uses, as the Systems screen's connection administrators do |
| `GET /admin/components/{scheme}/texts/{language}` | the translations an adapter carries of the texts it declares, or the platform's own under `rail8`, into one language; read by the same callers |
| `GET /admin/steps` | the step types of the node's modules and plugins, each with its `configSchema`, sorted by type |
| `GET /admin/modules` | the loaded modules and plugins, each with its version, api, SHA-256, where it came from and what it brings (part 5) |
| `GET`, `POST /admin/modules/{module}/{path}` | the admin services of the node's modules (part 5) |
| `GET /admin/git` | the node's last check of its git credentials: `credentials`, `repository`, `reason` (the formatter's text) and `checkedAt`, each null before the first (part 4) |
| `GET /admin/feed` | where each stream of the feed of message history to ClickHouse stands: `state` (`OK`, `BEHIND`, `DOWN`, `RECOVERING`, `RENUMBERED`, or `OFF` without ClickHouse), `shipped`, `waiting`, `lagSeconds`, `backfillDone`, `dropped`, `orphans`, `holder`, `shippedAt`, `blockedByPid`, `error`, `errorAt` |
| `POST /admin/feed/{stream}/rebuild`, `/renumber`, `/skip` | the repairs of a stream of the feed (action `feed.repair`): ship every row again, start over after a restore into a new cluster, drop the rows ClickHouse refuses; 404 `no-feed-stream`, 409 `feed-state` when the stream does not stand where the call needs it |
| `POST /admin/sessions`; `GET /admin/me`, `POST /admin/me/password`, `POST /admin/me/logout` | the login; who the caller is and every action it may do, its own password change, its logout |
| `GET /admin/users`, `GET /admin/users/{name}`, `POST /admin/users` | the users with their roles, who granted each, their block, live sessions and tokens; a new user |
| `POST /admin/users/{name}/roles`, `/block`, `/unblock`, `/password-reset`, `/sessions/end` | roles changed by difference, a block, a reset to a first password, the end of every session of a user |
| `GET /admin/me/tokens`, `POST /admin/me/tokens`, `POST /admin/me/tokens/{id}/revoke` | the caller's own live tokens with the ceiling, a new one, a revoke |
| `POST /admin/users/{name}/tokens`; `GET /admin/tokens?expiringWithin=…`, `POST /admin/tokens/{id}/revoke`, `POST /admin/tokens/ceiling` | a technical account's new token; every live token, those expiring soon, a revoke of any, the ceiling |
| `GET /admin/config`, `POST /admin/config/-/mocks` | the configuration of the environment: its generation, whether it allows mocks, and what each live node holds; the switch of mocks (`docs/ENVIRONMENT-CONFIGURATION.md`) |
| `GET /admin/config/connections`, `GET /admin/config/connections/{key}`, `POST …/{key}/-/save`, `/-/discard`, `/-/consent`, `/-/activate`, `/-/stop`, `/-/start`, `GET …/{key}/-/history` | the connections of the environment, each with its version in force, draft, consent, stop and history; the same routes under `/admin/config/systems` for the systems' instance names, without consent, stop and start |
| `GET /admin/config/export?kind&prefix`, `POST /admin/config/import?check` | the export of what is in force as one YAML file an object, without secret values or state; the import of such files, a dry run with `check=true`, else their drafts written all or none given the dry run's `expect` (`docs/ENVIRONMENT-CONFIGURATION.md`) |

The list of recent messages reads Postgres only. `from` and `to` are ISO-8601 instants at most 31 days
apart; it lists the messages whose arrival started at `from` or later and before `to`, each with its id,
flow, status, start, duration (from its arrival to the end of its latest recorded step) and the business
keys it carries, at most 500 to a page (50 by default). Its status is read when the page is read:

- `failed` while it is parked;
- else `running` while it is in `work`: queued, waiting for its retry, running, held, or stopping after a
  cancel;
- else `cancelled` when an operator cancelled it;
- else `failed` when a step of its latest attempt failed (a `sync` or `at-most-once` message);
- else `completed`. A `sync` or `at-most-once` message that is still running reads `completed` too,
  since nothing in Postgres marks such a run before a step of it fails.

A message is listed by its recorded arrival, so a flow with the recording level `errors` or `off` lists
none of its messages.

`GET /admin/message-status-counts` counts the rows the list shows for the same `from`, `to`, `flow`, `key` and
`step`, over all its pages, by the same status, in one SQL statement: the list's rows newest first, at most
2 000 001 of them, each given its status from the same snapshot. Nothing is stored for it. When the list has at
most 2 000 000 rows every number is exact and `since` is null. Otherwise `since` is the time the oldest counted row
arrived at, and every number is a lower bound. Each count is a transaction of its own in the counts' pool, which
sets READ COMMITTED, `statement_timeout = '5s'` and `plan_cache_mode = force_custom_plan` for itself alone. Postgres
applies that timeout to the statement's preparation and to its run, each on its own, so a count can spend almost
10 s in Postgres. When Postgres ends the count, by that timeout or by a cancel, the answer is 503 `counts-ended` with
`seconds: 5`, and no numbers. Every count reads the whole of the parked messages, the work queue, the operators'
cancels and the failed or retried rows of all the history kept: a count slows as those grow, and ends at the timeout
near three million of them.

The counts read the list's rows from the arrivals index alone where vacuum has marked the table's pages
all-visible, so `messages` is due for a vacuum after 500 000 inserted rows
(`autovacuum_vacuum_insert_scale_factor = 0`, `autovacuum_vacuum_insert_threshold = 500000`), not after 20 % of it is
new. V37 sets this and overwrites an operator's own value of those two parameters. `select reloptions from pg_class
where relname = 'messages'` shows the setting, and `select last_autovacuum, n_ins_since_vacuum from pg_stat_user_tables
where relname = 'messages'` shows when vacuum last ran and how many rows came since. Until it has run, the newest rows
are read from the table and the counts are slower.

V37 builds the arrivals index again, adds the index of failed and retried rows, and drops the arrivals index of
its own `messages` only, found through the table it belongs to. It runs at the start of a node while no other node
serves, as every upgrade here, and a database with many rows takes seconds. A start that fails in it, such as on a
database whose `messages` has no `messages_arrivals`, changes nothing. Until the first production run, such a
database is rebuilt: `docker compose down -v`.

The counts by status read the same messages of a time range (the same limit of 31 days) and, when it is
given, of one flow, with the same status, and answer every status, 0 included:
`{"completed":…,"failed":…,"running":…,"cancelled":…}`.

Configuration is by environment variables `RAIL8_*`; `RAIL8_ENV` is required, and any value other
than `dev` or `ci` is a deployed environment with stricter rules (a deploy only of a commit
reachable from `RAIL8_GIT_REF` and never one with no origin, a connection mocked only where the
environment's configuration allows mocks, and by default a synchronous Postgres standby).

`RAIL8_INSTALLATION`, the installation's name, is required too: lower-case letters, digits and
dashes, a letter or a digit first, at most 63 (`[a-z0-9][a-z0-9-]{0,62}`). An installation is one
pool of nodes with its database. The first node that starts over a database writes the name into
its table `installation`; a node whose name differs from the one the database records does not
start, and its one line names both. A database serves the installation it records and no other:
taking a copy of a database into another installation is not built.

### The node's secrets

A node takes the secrets of its own stores and access from its environment. Each can instead be
given as the absolute path of a file that holds it, the variable's name with `_FILE` added, as an
orchestrator mounts secrets:

| Variable | File form | Holds |
| --- | --- | --- |
| `RAIL8_PG_PASSWORD` | `RAIL8_PG_PASSWORD_FILE` | the Postgres password |
| `RAIL8_VALKEY_URI` | `RAIL8_VALKEY_URI_FILE` | the Valkey URI, with its user and password |
| `RAIL8_CLICKHOUSE_PASSWORD` | `RAIL8_CLICKHOUSE_PASSWORD_FILE` | the ClickHouse password of the feed of message history |
| `RAIL8_ADMIN_TOKEN` | `RAIL8_ADMIN_TOKEN_FILE` | the admin API's token |
| `RAIL8_GIT_TOKEN` | `RAIL8_GIT_TOKEN_FILE` | the token for the package repositories, imported once as `rail8.git` |
| `RAIL8_SECRET_<NAME>` | `RAIL8_SECRET_<NAME>_FILE` | the value of `secret://<name>`, imported once |
| `RAIL8_JOURNAL_KEY` | `RAIL8_JOURNAL_KEY_FILE` | the journal's master key (preferred as a file) |
| `RAIL8_SECRETS_KEY` | `RAIL8_SECRETS_KEY_FILE` | the secret store's key, required (preferred as a file) |

- A value given both ways, or a file that is missing, unreadable, empty, larger than 64 KiB or not
  UTF-8 text, refuses the start. The refusal names the variables and the path, never the value.
- One trailing line end is dropped; nothing else of the content is changed. A variable set to the
  empty string counts as not set.
- The files are read once at start: a new value takes a restart.
- The secret store is the only source of `secret://<name>`. A node that joins a store that was never
  written imports its `RAIL8_SECRET_<NAME>` variables, each as `<name>` in lower case with `_` as
  `-`, and `RAIL8_GIT_USER` with `RAIL8_GIT_TOKEN` as `rail8.git`, all or none, and logs one INFO.
  After that no node reads them: a node that finds one set logs one WARNING naming it. The import alone
  reads the file forms of these variables, `RAIL8_GIT_TOKEN_FILE` among them.
- A secret whose variable itself ends in `_FILE`, such as `secret://db-file`, is given as a file only:
  `RAIL8_SECRET_DB_FILE_FILE`. `RAIL8_SECRET_FILE` alone is the variable of `secret://file`.
- The node reads no S3 credentials today; a secret variable added later has the file form too.

### Running it

`deploy/compose` starts a node with Postgres, Valkey, an SFTP server and a party
that echoes, and deploys `examples/demo` from the checkout's `HEAD`, the checkout mounted as the git
repository `rail8`. The root `docker-compose.yml` is a smaller quickstart
(`docs/QUICKSTART.md`).

**Planned**
- One log of records per message, per interface and per connection, with levels and a threshold that
  can be changed at run time, holding the lines custom code logs.
- Metrics and alerts inside the platform, OpenTelemetry for export, with no required extra product;
  a full queue waits and alerts, it never drops.
- Named tokens at the command line and in the UI, and device credentials for the login
  (`docs/USERS-AND-ROLES.md`). Then the bridge closes: the shared token and the open loopback API go.
  No teams.
- An eighth role (`docs/USERS-AND-ROLES.md` lists them, seven built): Message sender, who sends a
  test message to a flow with a personal token as the password of basic authentication, by the entry
  (`docs/WHO-MAY-SEND.md`).
- The export and import of the configuration of an environment: one documented, versioned text format of
  one file per object. An export holds no secret value and no state; an import
  is a dry run, then drafts, and never deletes; a command of `rail8` does both from files
  (`docs/ENVIRONMENT-CONFIGURATION.md`).
- Monitor has three views: Messages and Connections from the start, Interchanges with party
  communication. Messages are searched by sender, receiver, party, instance name, what the caller
  proved itself with, and the tester of a test message (`docs/WHO-MAY-SEND.md`).
- Party communication with EDI and the management of APIs are part of the platform; each design
  says how a scenario of SAP PO and of SAP Integration Suite maps onto the model.
