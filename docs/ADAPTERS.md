# Writing an adapter

An adapter connects Rail8 to one kind of outside system. It is one class that implements `Adapter`, and `Receives`,
`Sends` or both: its description says what it is, its receive part takes messages in for a flow's input, and its send part
sends them out through a connection. It is built with the development kit:

- **the contract**, `rail8-api`, package `dev.rail8.api.adapter`: `Adapter`, `Receives`, `Sends`, the description and the
  scopes through which the node hands the adapter what it needs; the forms' types are in `dev.rail8.api.settings`;
- **the test suite**, `rail8-testkit`: the contract suite `AdapterContract`, which every adapter and its mock pass,
  `TestScopes`, the node's scopes over fakes, and `InMemoryAdapter`, from which a mock is made;
- **the sample**, `examples/webhook-plugin`: the adapter `webhook`, which receives HTTP POSTs and sends each message as an
  HTTP POST to a URL, and a package that uses it; the same adapter in Kotlin, `examples/webhook-kotlin`, and in Groovy,
  `examples/webhook-groovy`;
- **the template**, `bin/rail8 new-adapter`: the sample under your names;
- **the local run**, `bin/run-adapter`: a node with the adapter and the UI on your machine.

Commands run from the root of a Rail8 checkout.

## Prerequisites

A JDK 25, Maven 3.9 for the adapter's own build (the checkout builds itself with its `./mvnw`), Node.js 22.19 or newer
with npm, Docker, git, `curl` and `openssl`. A node runs on PostgreSQL 17 or newer; the kit starts one in Docker. On Windows run everything inside WSL 2 (Ubuntu): keep the checkout and the
adapter in the Linux file system, under `~`, not under `/mnt/c`, and give WSL a Docker, either Docker Desktop with its WSL
integration turned on for the distribution or Docker Engine installed in it.

Build the kit once, and again after a `git pull`. The build starts with `clean`: a build after a pull must not keep what the pull removed.

```sh
./mvnw -B -ntp -q clean install -DskipTests -pl :rail8-cli -am   # the contract and test suite in ~/.m2, the node's and the cli's jars
(cd ui && npm ci)                                           # the UI
```

## Create an adapter

```sh
bin/rail8 new-adapter ~/acme-adapter --scheme acme --package com.acme.rail8
```

The folder must not exist or be empty. `--scheme` is the adapter's type, the name its description gives it and the one an
endpoint file names as `scheme:`: a lower-case letter followed by lower-case letters and digits, and no type the node
already has (`http`, `sftp`, `mock`) nor `rail8` or `step`. The package defaults to `com.example.<scheme>`. The skeleton is
the sample under the new names:

| File | What it is |
| --- | --- |
| `pom.xml` | the build: `mvn package` writes the adapter's jar into `target/plugin` |
| `src/main/java/…/AcmeAdapter.java` | the adapter: its description and forms, its input's receive part and its connection's send part |
| `src/main/resources/META-INF/services/dev.rail8.api.adapter.Adapter` | the file that names the adapter's class, so the node finds it |
| `src/main/resources/META-INF/rail8/texts/acme/*.json` | the adapter's texts in Czech, German and Russian: its title, its forms' and its phrase's |
| `src/test/java/…/AcmeAdapterContractTest.java` | the adapter against the contract suite, over real sockets |
| `src/test/java/…/AcmeMockContractTest.java` | the adapter's mock against the same suite |
| `src/test/java/…/AcmeAdapterTest.java` | what the suite leaves to the adapter: its own answers and refusals |
| `src/test/resources/forms/acme.json` | the forms as the adapter first served them, which its connection form only adds to |
| `package/` | a package that uses the adapter: an in endpoint, an out endpoint, a flow, a test case and a fixture |
| `.gitattributes`, `.gitignore` | `* -text`, so git keeps every file's bytes as written, and the build's `target/` left out |

The folder is a git repository on `main`, and its first commit holds every file above; the commit's author is your git
identity. A node deploys the package from a commit, never from the files beside it: commit what you want deployed.

`--language kotlin` or `--language groovy` writes the same adapter in that language: `src/main/kotlin` or
`src/main/groovy` in place of `src/main/java`, the same for the tests, and no `AcmeAdapterTest`. Its `pom.xml` puts the
language's runtime into the adapter's jar, since the node does not have it, so that jar is a few megabytes. The contract
is the same Java API from either language: in Kotlin the fields of the description are `@JvmField` constants of the
adapter's companion object; in Groovy the classes are `@CompileStatic`, and since a closure fits both of Vert.x's
`Future.map` methods, the one taking a function and the one taking a value, the sample uses `compose` and `mapEmpty`.

It builds and passes the contract suite as written; it speaks HTTP. The comments marked `HTTP:` in `AcmeAdapter.java` are
where your protocol goes. The rest is what every adapter keeps: a message arrives before any byte of it is read, its answer
comes from the flow's acknowledgement alone, the message id goes to the party, a send is cut at its deadline, and a stop
waits for the messages it delivered. Then change the forms to your fields, and the package's endpoint files with them.

## One adapter, its description and its forms

The node finds the adapter by `META-INF/services/dev.rail8.api.adapter.Adapter` and builds it once, with its public
constructor that takes no arguments. `describe()` answers what it is:

```java
static final Description DESCRIPTION = Description.of(TYPE, Adapter.API)
        .title("Webhook")
        .forms(FORMS)
        .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort()
                .presents(CredentialKind.BASIC, CredentialKind.API_KEY, CredentialKind.OAUTH2, CredentialKind.CERTIFICATE))
        .send(SendSide.of(Exchange.BOTH).target(URL))
        .phrase("status-from", "HTTP {status} from {connection}")
        .build();
```

- **The type** and **the api**: `Adapter.API` is the version of the contract the adapter is built against.
- **The title**: the name people read for the adapter, in English plain text, such as `SFTP` or `Direct call`; at most 64
  characters, with no control character and no brace. Screens name the adapter by it, never by its type. An adapter
  without one still loads, with a WARNING in the node's log, and the contract suite fails it.
- **The phrases**, below: each code the adapter says, with its English template.
- **The forms**, below: the fields an endpoint of the adapter may set.
- **The receive side**, for an adapter that implements `Receives`. Its mode says how it takes messages: `LISTENS` on
  every node (`.onNodePort()` for the node's own HTTP port, or `.listensOn(host, port)` for a port of its own),
  `CONNECTION` over one lasting connection on one node at a time, `ROUNDS` in rounds on a schedule the platform owns.
  `.presents(..)` names the credentials its callers present (`CredentialKind`: `BASIC`, `API_KEY`, `CERTIFICATE`,
  `OAUTH2`); none by default.
- **The send side**, for an adapter that implements `Sends`. `.target(url)` names the connection field of the party's
  URL (or `.target(scheme, host, port)` its host and port), by which the platform limits the sends to one party;
  `.logins(..)` names how the adapter logs in to it.
- **The exchange** of each side: `ONE_WAY` (the message only), `REQUEST_REPLY` (a request and its reply) or `BOTH`.

`begin(AdapterScope)` and `end()` are optional: the node calls `begin` once, after it loaded the adapter, and `end` when it
stops. The `AdapterScope` holds what every part may use: the node's clock, timer, id generator, Vert.x and HTTP port. A
part takes them from its scope (`connection.adapter()`, `input.adapter()`), never from a clock or timer of its own.

### The two forms

The description's `Forms` is `new Forms(connection, flow, reach)`:

```java
static final Forms FORMS = new Forms(
        Settings.of(URL, TIMEOUT_MS),
        Settings.of(HttpIngress.ADDRESS, PATH),
        Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));
```

- **The connection form** describes what is the same for every flow that sends to one system: where it is and how to log
  in, such as a URL, a host and port, a user, a password. A secret field is never handed over as text; see
  [Secret fields](#secret-fields).
- **The flow form** describes what one flow sets: on an input, where its callers reach it (the sample's `address`); on a
  send, its own part of the target (the sample's `path`), a directory, a polling interval.
- **The reach** says, for each direction the adapter serves (`IN`, `OUT`), whether a use of that direction reaches a
  connection (`Reach.CONNECTION`) or not (`Reach.NO_CONNECTION`). A direction missing from the map is one the adapter does
  not serve, and an endpoint of it is refused at deploy. A send always goes through a connection: an adapter whose out
  direction reaches none is refused when the node loads it.

A field is built with `Field.text`, `Field.integer`, `Field.bool`, `Field.secret` or `Field.choice` (its values made with
`Choice.of(value, label)`), each with a name, a short English label and a help text, then narrowed with `.in()` or
`.out()`, `.required()`, `.byDefault(..)`, `.min(..)`, `.max(..)`, `.range(..)`, `.pattern(..)`, `.tab(..)` and
`.visibleWhen(..)`. A field is typed: `Field.text` is a `Field<String>`, and `Field.integer` a `Field<Long>`, since every
whole number is a `Long`. The node sets `flow` and `maxBodyBytes` itself, so no form has a field of those names.

```java
static final Field<String> URL = Field.text("url", "URL", "The URL each message is posted to, such as https://partner.example/hook. "
        + "No user name or password in it.").required().pattern(NO_USER_INFO).out().server();
static final Field<Long> TIMEOUT_MS = Field.integer("timeoutMs", "Timeout (ms)", "How long a request may take, in milliseconds.")
        .min(1).byDefault(30_000).out();
```

`.server()` marks the fields of the connection form that name the server the adapter connects to: a URL, a host, a port,
each a text or an integer field. They say where the connection's secrets go: a secret goes to a server no earlier version
of its connection sent it to only with the secret administrator's consent. No other field counts, so a change of a
path, a time limit or a proxy needs no consent. A connection form that holds a secret field and no `.server()` field is
refused, and the adapter does not load. The template marks its `url`.

The connection form only adds. Stored connection values, exports and consents outlive a release, so a connection field
keeps its name, its type, its `.server()` mark and its default, is never made required or narrowed (its range, its
pattern, its choices), and a new field is optional or has a default. The contract suite checks this against the forms
recorded in `src/test/resources/forms/<type>.json`; a test with no such file fails and prints what to write in it. Write
the file once, for a new adapter; a change the rule refuses is a new adapter, with a new type.

In a package, an endpoint file of `direction: in` sets an input's flow form, and one of `direction: out` sets a
connection, its key the endpoint's id, together with the flow form of the steps that send through it. Both forms give each
value its default when the file sets none. On an out endpoint `maxBodyBytes` is the reply's limit.

The UI reads the forms from `GET /admin/components`, format 2: for each type its `title` and `titleKey`, its `reach`, the
fields of each form with their label, help, type, default and rules, and the tabs. Every label and help text has a text
key, derived and never written: `<type>.field.<name>.label` and `<type>.field.<name>.help` for a field,
`<type>.field.<name>.choice.<value>` for a choice, `<type>.tab.<id>` for a tab of the adapter's own and `rail8.tab.<id>`
for a common one. The title's key is `<type>.title`, a phrase's `<type>.phrase.<code>`, and a retry condition's label
`<type>.retry.<name>`. The types `rail8` and `step`,
and every type that starts `rail8.` or `step.`, are the platform's and no adapter may take them.

An adapter carries its own translations of those texts in its jar:
`src/main/resources/META-INF/rail8/texts/<type>/<language>.json`, one flat JSON object of its keys to ICU messages, the
form of the UI's own texts, such as `{"acme.field.url.label": "Adresa URL"}`, at most 256 KiB a file and 64 files a
type. The language is two or three lower-case letters, perhaps a dash and two upper-case letters (`cs`, `pt-BR`); English
is the text in the code, so a jar needs no `en.json` and the UI asks for none. The node serves each file at
`GET /admin/components/<type>/texts/<language>`, and the UI shows the adapter's English for every key a language lacks.
A file over the limit, or one that is not a flat object of strings, is left out with a WARNING in the node's log, and the
adapter shows its English. A key the adapter does not declare is left out alone, with a WARNING; the rest of its file is
kept. The contract suite fails for a translation that holds an undeclared key or does not parse as ICU. A form's text
fails when it names other arguments than its English (`{count}` for `{n}`), or the same argument with another type (a
`plural` for a plain one). A title's translation fails when it has an argument, is blank, is over 64 characters or holds
a control character. A phrase's template is no ICU message: its arguments are its placeholders' names, and its
translation fails when it names fewer or others; their types are free, so `{size, number}` or a `plural` on `{size}` is
allowed. In ICU an apostrophe before a brace quotes it, so the template's `'{setting}'` is written `’{setting}’`,
`„{setting}“` or `''{setting}''` in a translation, never `'{setting}'`, which would lose the argument. The names of
`ui/locales/<language>/terms.md` stay in English in a translation, as they do in the UI's own texts. The template ships
`cs`, `de` and `ru`.

## The send part

`send(ConnectionScope)` builds the send part of one connection, shared by every flow that sends through it. The node
builds it at deploy, in the background, ahead of the connection's first message, and again when a send finds none or one of
an older version of its connection. Building it opens nothing and reads no secret's value; a throw fails the sends that
needed it, retryably. The sample reads its connection's fields there:

```java
ConnectionPart(ConnectionScope connection) {
    this.url = connection.get(URL);                 // required: always set
    this.timeoutMs = connection.get(TIMEOUT_MS);    // has a default: always set, a Long
    this.timer = connection.adapter().timer();
    this.client = connection.adapter().vertx().createHttpClient();   // connects at its first request
}
```

`get` reads a field that is always set: a required one or one with a default. `find` reads any other, and answers `null`
when the endpoint leaves it out; `get` on such a field throws, so the compiler and the first test say which one you need.

`Send` is a function, `(out, use, message) -> Future<Envelope>`, run on the message's virtual thread for each send:

- `out` is the message to send: its id (also in the header `x-message-id`, which the party should get), its headers and
  its body, which `out.body().open()` streams from the blob store afresh each time it is called;
- `use` is the flow's use of the connection: the flow and step that send, the flow form's values (`use.get`, `use.find`)
  and the reply's limit;
- `message` is the send's own scope: its deadline, and the two ways a send ends.

```java
String path = use.find(PATH);                       // optional: null when the endpoint sets none
...
if (status == 204) return ended.map(none -> message.sent(out.headers(), out.props(), out.keys()));
if (status / 100 == 2) return message.reply(headers(res.headers()), out.props(), out.keys(), res);
```

**Sent or reply.** `message.sent(..)` ends a send whose party took the message one way: the outcome is the message
itself, which goes on to the next step as it was. `message.reply(..)` ends one whose party answered: the node streams
the reply's body into the blob store under the message's next key, within the reply's limit, and the reply goes on as the
next step's message. The send side's exchange says which of the two the adapter may use (`BOTH` for either). A send ends
once: a second call, or a call after the send's future settled, fails.

**A refusal** fails the future with a `NackException`, retryable (the party is busy or down) or final (the message is
wrong for it). Any other failure counts as retryable. Its reason names what failed and where, such as `HTTP 500 from
party`, and never the party's answer: the reason is logged and shown to every operator, while the answer may hold what
only the message's readers may see.

**Retry conditions.** A send side may offer the faults a flow's send step can choose to retry, its `retryOn`: each a
`RetryCondition` with a name and an English label, `RetryCondition.of("timeout", "Timed out")`, or one that takes codes
within bounds, `RetryCondition.coded("status", "Status code", 100, 599)`; `.byDefault()`, or `.byDefault("429,500-599")`
for a coded one, puts it on the list a new step starts with. The http adapter offers three:

```java
.send(SendSide.of(Exchange.REQUEST_REPLY).target(URL).retryOn(
        RetryCondition.of("connection", "Connection failed").byDefault(),
        RetryCondition.of("timeout", "Timed out").byDefault(),
        RetryCondition.coded("status", "Status code", 100, 599).byDefault("429,500-599")))
```

A send that meets a condition fails with an exception that implements `RetryCondition.Met`, its `condition()` the name and
its `code()` the code of a coded one, or with a failure whose cause chain holds one, such as a retryable `NackException`
whose cause is the `Met`. The node finds the first `Met` in the chain and lets the step's `retryOn` decide; a failure
without one keeps the rules a refusal has. A name is lower-case letters and digits in words joined by single dashes, of at
most 32 characters; a label is at most 64 characters, without a brace; a side offers at most 16 conditions, codes run from
0 to 999999999, and the build refuses a condition named twice, bounds out of order, default codes outside them, and codes
on one that takes none. A name never changes once shipped. A side that offers none, as most do, refuses every `retryOn`.

**Phrases.** A reason a screen can translate is a phrase: a code, an English template with `{name}` placeholders, and the
placeholders' values. The adapter declares each phrase it says on its description, `.phrase(code, template)`, and says it
with `DESCRIPTION.say(code, name, value, ...)`; the sample says its refusal so:

```java
new NackException(DESCRIPTION.say("status-from", "status", status, "connection", Ref.connection(name)), retryable)
```

A code is lower-case letters and digits in words joined by single dashes, such as `status-from`, of at most 64
characters. A template is at most 512 characters with at most 16 placeholders; every character but a placeholder is
literal, an apostrophe included, so a brace that is no placeholder is refused. An adapter declares at most 256 phrases. A
value that names an object of the platform is a `Ref` (`Ref.connection(..)`, `Ref.flow(..)`, `Ref.setting(..)`), which a
screen shows by its name. The English, `english()`, is the text the logs and the recorded failure show. A code and its
placeholders' names never change once shipped. `say` with a code the adapter does not declare makes a malformed phrase,
shown only as its bare English, and the contract suite fails the case that said it. A class that does not hold the
description may make the same phrase with `Phrase.of(code, template, ...)`, its declared code and template; the contract
suite fails a case in which the adapter fails with a phrase of its own that it does not declare, or declares with another
template.

**The deadline.** The part re-reads `message.deadline()` while a send is open and cuts its transport once no time is left,
also for a request it obtained after that moment: such a request is reset and never reaches the partner. With no time
left at the start, it sends nothing.

**Prepare and close.** `prepare()` is optional: the node runs it in the background once the part is built, to log in or
open a session. Its outcome sets only the connection's status and log; it never holds a deploy or a send. `close()` is
called once, after every send the part took and its `prepare()` have settled. A part that finds its connection broken
outside a send calls `connection.broken(cause)`: the next send that needs the part gets a fresh one.

## The receive part

`receive(InputScope)` builds the receive part of one flow's input, at each deploy, restore and restart of that input.
Building it opens nothing and reads no secret's value. A `Receive.Listener` binds, mounts or connects in `start()` and
undoes it in `stop()`; a `Receive.Rounds` runs one `round()` each time the platform's schedule asks.

For each message, in this order:

1. **Arrive**: hand what the caller presented to `input.arrive(presented)`, before any byte of the body is read. On the
   node's HTTP port, `input.adapter().http().presented(request)` reads it from the request's head and its TLS session:
   `Authorization: Basic` or `Bearer`, then `X-API-Key`, then the TLS peer chain; call it inside the mount's handler. The
   arrival either admits this one message or fails with a `Refused`, which the adapter answers in its protocol, reading,
   storing and delivering nothing (on the node's port, `http().refuse(request, refused)` writes the node's own answer).
2. **Deliver**: `arrival.deliver(headers, props, body)` streams the body into the blob store under the input's limit and
   runs the flow. A body over the limit fails with `BodyNotTaken`, its cause a `BodyTooLargeException`.
3. **Answer** with the flow's `Ack` alone: accepted, a reply, or a refusal, retryable or final.

An input on the node's HTTP port mounts itself in `start()` with `input.adapter().http().mount(input, handler)`, at its
type's prefix and its `address`: the template's `address: /orders` is served at `/acme/orders`. The node opens one HTTP
port, shared by every adapter that takes HTTP requests, and routes a request by its path; two flows at one path are
refused at deploy. The mount's handler is called on an event loop, which every adapter's requests share, so it never
blocks there: it pauses the request, and the arrival and the delivery complete later.

A receive part that loses its connection after its start calls `input.broken(cause)`; leave the waiting and the next
attempt to the node, which stops the part and starts a fresh one after a delay that grows with each failure in a row. A
part that cannot break once started, such as one mounted on the node's HTTP port, never calls it.

## Secret fields

A secret field names the kinds of secret it takes, in the order the adapter prefers them:

```java
Field.secret("password", "Password", "The user's password, or the user and the password together.",
        Secret.Kind.VALUE, Secret.Kind.CREDENTIALS)
```

`Field.secret(name, label, help)` with no kind takes a plain value (`Secret.Kind.VALUE`). The forms serve the kinds as
`"kinds": ["value", "credentials"]`. A kind is one of:

- `VALUE`, a plain text, read with `value()`;
- `CREDENTIALS`, a user and a password, read with `credentials()`;
- `KEY_PAIR`, a private key, its public key and its certificates, read with `keyPair()`.

In an endpoint file a secret field holds a reference, `secret://<name>`, to a secret in the node's secret store. Its kind
must be one the field takes, or the deploy is refused naming the endpoint, the option and the secret, never its value.
A field that takes `VALUE` also takes a plain value written in the file. Any other option takes only a reference to a
plain value.

`connection.get(field)` of a secret field is its handle, a `Secret`, whose text is only its reference; asking `kind()` or
`reference()` reads nothing. The adapter reads the value once at each login, session or handshake, in `prepare()` or in a
send, and uses that one value for the whole of it. It never reads a value while it builds a part, and keeps none beyond
one session. A secret overwritten in the store is then what the adapter's next session uses, with no new deploy. A secret
deleted and created again with another kind fails the handle's next read, naming both kinds, until the flow is built
again.

A problem the node finds in an endpoint's config is one line, `endpoint '<id>' config (environment <env>) at '<path>':
<message>`, and in the forms' own check (`Settings.check`) each problem has a stable code: `required`, `unknown`, `min`,
`max`, `pattern`, `choice`, `type`, `direction` or `exactlyOne`.

## Test it

```sh
mvn -f ~/acme-adapter/pom.xml verify                                           # the contract suite and the adapter's own tests
bin/rail8 validate --plugins ~/acme-adapter/target/plugin ~/acme-adapter/package
bin/rail8 test --plugins ~/acme-adapter/target/plugin ~/acme-adapter/package   # the package's flow tests, a mock in the adapter's place
```

`AcmeAdapterContractTest` extends `AdapterContract` and supplies, for each side the description declares, what the suite
needs to drive it: for the receive side the input's values and a `send(..)` that sends one message in the adapter's
protocol and returns the answer as an `Ack`; for the send side the connection's values and a `SendPartner`, the far side
that records what it got, replies when told to, and holds its answers when told to. Its constructor hands the suite a
`TestScopes` with an HTTP port of the test's own, `SharedHttpPort.loopback(..)`, so the input mounts as it would on the
node. The cases of a side the adapter does not declare are skipped.

Every adapter ships a mock that passes the same suite: `AcmeMockContractTest` runs it over
`new InMemoryAdapter(AcmeAdapter.DESCRIPTION, HttpIngress.ADDRESS, AcmeAdapter.URL)`, the testkit's in-memory adapter under
the adapter's own description, its inputs listening on their address and its connections sending to a party in memory
named by their URL. Change the two fields to the ones that name your input and your partner.

What the suite checks:

- the texts: the adapter declares a title; the connection form only adds to the recorded one; every translation, of the
  forms, the title and every declared phrase, keeps the keys and arguments of its English; and each failure of the adapter's
  that a case receives says a phrase it declares, with the same template (only the outermost phrase: its cause may be
  another's);
- the receive side: a build opens nothing; each message reaches the flow once, with its body intact, and the caller gets
  the flow's answer; each kind of credential the side presents arrives as that kind; an arrival delivers once; a body over
  the limit is not taken, while a failure of the flow's own stays the flow's; a stop refuses new callers, waits for the
  answers it owes and delivers nothing late; a break is reported once;
- the send side: a build sends nothing; each send reaches the party with its message id and its body; with no time left
  nothing reaches the party, and a send still open at its deadline is cut and fails retryably; a reply lands under the
  next key of its attempt and within its limit; a send ends with one `sent` or one `reply`, as its side allows; the part
  closes once, after its sends and its `prepare()`;
- the retry conditions the send side offers: each, provoked, fails the send carrying it, with a code within its bounds
  where it takes codes. The test provokes each by overriding `provoke(partner, condition)`, which sets the partner up and
  returns the connection's values for that send, such as a URL nobody listens on for `connection`; its mock's test calls
  `((InMemoryPartner) partner).failWith(condition.name(), code)`. A side that offers none skips the case.

A certificate on the node's HTTP port is read from the TLS session, which the test's loopback port does not have, so the
suite does not present one there.

## Run it with the UI

```sh
bin/run-adapter ~/acme-adapter
```

It builds the adapter's jar, starts an empty Postgres of its own in Docker, starts a node with the adapter's
`target/plugin` as its plugins (admin API on `127.0.0.1:18081`, with an emergency key and a secret store's key made for
the run, as `openssl` makes it), makes the node's first users with `rail8 bootstrap`, deploys `package/` as the adapter's
`HEAD` commit holds it (the node reads the folder's repository, with `RAIL8_GIT_PATH=package`), starts a party that
answers every request with the body it was sent on `127.0.0.1:18091`, and runs the UI on **http://localhost:5173**. The UI
needs no login: it runs as the technical account `deploy`, which the script gives the roles `operator` and
`message-bodies` so that Messages reads what the node stored. Its token is in `target/run-adapter/token`. The node's HTTP
port, where the adapter's inputs are served, is `127.0.0.1:18090`. The ports 18081, 18090, 18091 and 5173 must be free;
the quickstart's node may keep running, its UI may not.

- **Packages** lists `package` under the folders that are no package, since git keeps the adapter's whole folder, which
  is the run's working folder. Its tab shows the tree of the package's flows and endpoints; an endpoint opens in its form,
  drawn from your forms, and Ctrl+K finds it too. Edit, change a setting, Check, and Save writes the file in your folder.
- **Send a test message** through the adapter. For the template's package, from another terminal:

  ```sh
  curl -X POST --data-binary @$HOME/acme-adapter/package/fixtures/order.xml -H 'Content-Type: application/xml' localhost:18090/acme/orders
  ```

  The flow keys the order by its id and sends it through the connection `partner` to the party, whose answer is the
  reply: `<Order><Id>7</Id></Order>`.
- **Messages** finds it: key name `orderId`, value `7`. Its timeline shows the arrival and the steps `orderId` and `partner`.

Ctrl+C stops everything and removes the Postgres container. The node's log is `target/run-adapter/node.log`. Every run
starts empty: after a change to the adapter, or a Save you want deployed, commit it and run `bin/run-adapter` again. When
`package/` differs from `HEAD`, it says so in one line before the deploy: the uncommitted changes are not deployed.

## Install it on a node

```sh
mvn -f ~/acme-adapter/pom.xml package
```

Put the jar from `target/plugin`, or a folder of jars, into the folder that the node's `RAIL8_PLUGINS` names, and
restart the node. Each jar, or each folder of jars, loads in a class loader of its own, which shares only the contract,
Vert.x core, Netty and SLF4J with the node: a library the adapter needs beyond those goes into its folder of jars or its
own jar. The node logs the adapter's type, version, api version and the SHA-256 of its jars, and refuses an adapter built
against another api, naming its version. Plugins built on the earlier api 0.4 still load unchanged.
