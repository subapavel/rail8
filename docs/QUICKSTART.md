# Quickstart: run Rail8 and its UI on your machine

One node with its Postgres and a party echo in Docker, and the UI in your browser, all from one terminal. The demo
package (`examples/demo`) is deployed to the node, an invoice is sent in and found in the UI. Commands run from the
repository root.

## Prerequisites

| Tool | Version | Install |
| --- | --- | --- |
| JDK | 25 | any distribution, e.g. Temurin |
| Maven | none | the repository's `./mvnw` wrapper fetches the Maven it needs (3.9.11) and builds everything |
| Node.js | 22.19 or newer | with npm |
| Docker | Compose v2 | Docker Engine on Linux, Docker Desktop on macOS and Windows |
| PostgreSQL | 17 or newer | only for a node you run against your own Postgres; the quickstart starts one in Docker |
| `curl`, `git`, `jq`, `openssl` | `git` 2.30 or newer | `git` with your name and email set (`git config --global user.name`, `user.email`): you commit what you deploy |

The scripts are shell scripts. On Windows run everything inside WSL 2, with Docker Desktop's WSL integration on and the
repository cloned inside the WSL file system.

## First run

```sh
git clone https://github.com/subapavel/rail8.git && cd rail8
./mvnw -B -ntp -q clean package -DskipTests -pl :rail8-node,:rail8-cli -am   # the node's jar, which the image copies, and bin/rail8
(cd ui && npm ci)

mkdir -p ~/rail8-workspace && cp -r examples/demo ~/rail8-workspace/demo   # once: the packages the endpoint forms edit
cp -r mapping/corpus ~/rail8-workspace/mapping-corpus                     # once: the mappings the mapping studio edits
(cd ~/rail8-workspace/demo && git init -q -b main && echo '* -text' > .gitattributes && git add -A && git commit -qm 'The demo')   # once
(cd ~/rail8-workspace/mapping-corpus && git init -q -b main && echo '* -text' > .gitattributes && git add -A && git commit -qm 'The mapping corpus')   # once

export RAIL8_ADMIN_TOKEN=$(bin/rail8 key new)      # the node's emergency key: it makes the first users and does nothing else
[ -s ~/.rail8-secrets-key ] || { t=$(mktemp ~/.rail8-secrets-key.XXXXXX) && openssl rand -base64 32 > "$t" && ln "$t" ~/.rail8-secrets-key; rm -f "$t"; }
export RAIL8_SECRETS_KEY=$(cat ~/.rail8-secrets-key)   # the secret store's key: made once, kept
docker compose up -d --build                       # the node, its Postgres and the partner echo
until curl -sf localhost:8081/health >/dev/null; do sleep 2; done
bin/rail8 bootstrap --admin owner --deploy-account deploy --token-file ~/.rail8-deploy-token \
  --role connection-administrator --role secret-administrator   # prints owner's password, once: keep it
export RAIL8_TOKEN=$(cat ~/.rail8-deploy-token)   # the token of the account `deploy`: developer, connection and secret administrator
deploy/quickstart/configure                       # the environment: the connections and instance names of the demo's systems
bin/rail8 deploy demo HEAD --expect none          # the demo's last commit, deployed to a node that runs no demo yet
```

`owner` is the administrator, with a password of 32 characters that only that one line showed. `deploy` is a technical
account: it has a token, no password. The token file holds the token alone and only you can read it; the token lasts 90
days, then an administrator issues `deploy` a new one in **Users** (New token…). Nothing here is a fixed value: the key
is new each time you start the node, and the password and the token are made by the node. `bootstrap` makes the two
accounts once: a second run is refused (`the name owner is taken`).

The demo's systems are set in the environment, never in a package: the parties' ERPs `acme/erp` and `globex/erp`, and our
`billing`, each with its connections. A flow of `schemaVersion: 2`, such as `sftp-invoice`, names a connection by its key, such as
`acme/erp/rest`, and the environment the node runs in holds where that connection is and how it logs in. The deploy
refuses a flow whose connection the environment does not set, so `deploy/quickstart/configure` sets the quickstart's first:
it imports `deploy/quickstart/config/`, a file per connection and per system (the parties at the echo,
`http://localhost:8090`; `billing/sftp` at the stack's SFTP server, its password and host key as `secret://` references to
the two secrets below; the instance names `ACME-ERP-DEV`, `GLOBEX-ERP-DEV` and `BILLING-DEV`), and puts each in force. A
second run puts nothing in force that is already. The UI's **Systems** screen, under Configure, lists the three systems
with their parties and instance names; a system opens to its connections, each with its type and whether it is set,
mocked, stopped or missing in this environment, never a value, and **Where used** lists the flows that use it.
**Parties**, beside it, lists `acme` and `globex` with their systems. The screens do not edit yet: to change the quickstart's
environment, change a file there and run the script again, or use `bin/rail8 config` (`bin/rail8 help`).
`--role connection-administrator --role secret-administrator` gives `deploy` the two roles the script needs, so that each activation also consents to where a connection sends its
secrets. That is the quickstart's shortcut: outside it, an administrator gives these roles to an account on purpose, in
**Users**, and only to an account that should change the environment.

The secret store's key is the one value you keep. The node seals every secret it holds in Postgres under it, and refuses
to start without it. The first of the two key lines writes 256 random bits to `~/.rail8-secrets-key` once, readable only by
you, and never replaces a file that holds something; the second exports it. An empty file, left by a failed `openssl`, is
not replaced either: delete it and run the line again. Without the file the node cannot open the secrets in its database:
its start is refused with "rows of the secret store are sealed under keys this node does not hold". Then start from
"First run" after `docker compose down -v`.

The installation's name is `RAIL8_INSTALLATION`, a name you give: lower-case letters, digits and dashes, at most 63
characters, the first a letter or a digit. A node does not start without it, and the quickstart's `docker-compose.yml` sets it
to `quickstart`. Use the same name on every node of one installation. The node's first start writes the name into its
database; a node of another name does not start over that database, and its one line names both names. Every answer of the
admin API names the installation in `Rail8-Installation`.

The node's first start imports the demo's two secrets, the SFTP password and the SFTP host key's fingerprint, from its
`RAIL8_SECRET_*` variables into the store, once, and logs one INFO naming them. After that it reads no such variable: a
value you change later is entered in the store, or the database starts empty again after `docker compose down -v`.

The working folder `~/rail8-workspace` holds the packages as git repositories, each named as its folder: the demo is the
repository `demo`, and the mapping studio's sample mappings, with their structures and cases, the repository
`mapping-corpus`. The node mounts the folder read-only and deploys a commit of a repository in it, never the files
beside the commit, so a change is deployed once it is committed. The folder must exist before the first `up`.

Start the UI without a token, so that it asks you to log in: `env -u` takes the two variables out of its environment.
(With `RAIL8_TOKEN` set the UI runs without a login as the account `deploy`, which may not read messages.) On Windows
with the working folder in WSL, run Vite in that WSL distribution so opening an editor reads the files on the local
Linux filesystem.

```sh
cd ui && env -u RAIL8_TOKEN -u RAIL8_ADMIN_TOKEN RAIL8_WORKSPACE=$HOME/rail8-workspace npm run dev
```

Leave the terminal running and open **http://localhost:5173** in your browser. If that port is occupied,
add `RAIL8_UI_PORT=5175` before `npm run dev` and open **http://localhost:5175**. Log in as `owner` with the password
`bootstrap` printed. `owner` is an administrator and holds
no other role, so, once: open **Users**, choose Roles… on `owner` and give it `developer` and `operator`, so the other
screens open; and on `deploy` give `operator` and `message-bodies`, so that its token reads the messages below.
The menu at the left lists the screens; each opens in a tab of its own in the row under the header, Ctrl+K (⌘K on a
Mac) finds a screen, an open tab or an artifact of any package, a flow, an endpoint, a mapping or a test, by its name or
its path, and Ctrl+B (⌘B) folds the menu to its icons.
The UI has **Messages**, the list of the messages the node recorded, and **Packages**, each package of `RAIL8_WORKSPACE`
with its description, branch, last commit and changed files, found by its name or its
description in the search above the list, each opening a tab of its changes, artifacts and history. A package's **Artifacts** tab is one tree of its folders, each holding its flows, endpoints,
mappings and tests and every other file, with the artifacts that use it, and a folder whose `folder.yaml` gives a namespace shows it beside its name.
A flow opens in its picture, an endpoint in its settings form, a mapping in the mapping studio. Above the tree, the kind
buttons and the filter box show only the flows, say, or what a name, a path or a namespace holds. Choosing a folder's
name chooses it: **New folder…**, **New flow** and **New mapping** in the card's corner then write into that folder, and
into the package's root, or `flows/` and `mappings/`, when none is chosen. **Edit folder…** on a folder's row sets its
namespace and its description in its `folder.yaml`. The tree does not move or rename files yet. The UI sends its
`/admin` requests to the node on `localhost:8081` with your session, which the browser never sees.

The studio's mappings are the `*.mapping.json` files in `RAIL8_WORKSPACE`, such as
`demo/greeting/mappings/greeting`, and the schemas a mapping reads are the files its bundles name, relative to its
file, so a mapping works in any folder. The package `mapping-corpus` holds the studio's sample mappings: its
**Artifacts** tab lists them, with **New mapping**. Packages lists packages only: a folder of `RAIL8_WORKSPACE` that is no
package is not listed, and Ctrl+K finds its mappings, whose breadcrumb opens the folder's tab. Listing them needs no
node; opening, saving, compiling and testing a mapping ask the node, so they need it running. With
`RAIL8_READ_ONLY=true` the studio saves and creates nothing.

An endpoint's form is drawn from the forms its adapter describes, which the node serves, so it needs the node
running. It opens read-only; Edit, change a setting, Check, and Save writes the file in the working folder, changing only
the lines of the settings you changed. Commit the change and deploy it, from the repository root in another terminal
where `RAIL8_TOKEN` is exported:

```sh
deployed=$(git -C ~/rail8-workspace/demo rev-parse HEAD)   # the commit deployed before the edit
git -C ~/rail8-workspace/demo add -A && git -C ~/rail8-workspace/demo commit -qm 'An edit'
bin/rail8 deploy demo HEAD --expect "$deployed"            # replaces that commit, and only that one
```

Every deploy names the state it replaces: `none` for a package the node does not run yet, else the commit the node runs.
When the node runs another commit, the deploy is refused (`412`) and nothing changes; the answer's `replaces` names the
commit the node runs, and `bin/rail8 deploy demo HEAD --check` answers it too.

The UI does the same from **Packages**: open `demo`, choose Commit…, write the message and choose **Commit and deploy**.
Deploy… deploys the last commit, and **Deploy this commit…** in the History tab deploys an earlier one, which goes back
to it. The dialog checks the commit on the node first and shows the flows it adds, swaps and removes, or every problem;
Deploy then deploys it over the commit the check found. Uncommitted changes are never deployed.

To work on a package that is already on a git host, get it from the UI: in **Packages** choose **Get a package…**, paste
the repository's https or ssh address, as its Clone button gives it, and choose **Get**. The dialog shows the folder it
goes into, named as the repository, and the package opens in its tab once git has cloned it. git signs in with your own
credential helper, ssh agent and keys; when it cannot, the dialog shows what git said, and `git ls-remote <address>` in a
terminal, where git can ask, sets it up. The local node reads the working folder, so the package deploys at once; a node
elsewhere deploys it only from a repository of the same name on its own git host.

A package's **Dependencies** tab lists what its `package.yaml` declares: each dependency's pin in `package.lock`, the
folder of the working folder that holds its name and version, at that folder's `HEAD`, and what the node resolved for it.
**Lock** pins every dependency to that folder's `HEAD` through `bin/rail8 lock`, which the build above made; a
dependency whose folder has uncommitted changes is refused with the reason. The new `package.lock` then shows in the
Changes tab, pin by pin, and is committed like any other change.

With `RAIL8_READ_ONLY=true` the forms only show the files, as on a server.

To see the demo flows as pictures, open `demo` on **Packages**, choose its **Artifacts** tab and, in the Flows card, a
flow, such as `invoice-sync`, or find it with Ctrl+K. Its tab draws the flow from
left to right inside a labelled frame: the system that calls it arrives on the left, then each step, a router's
branches side by side, each with its own steps (`invoice-sync`'s router By currency forks into Domestic, which maps with
`toDomestic` and sends with `domestic partner` to `partner-domestic`, and Foreign, which maps with `toForeign` and sends
with `foreign partner` to `partner-foreign`), a call of another flow beside the step that makes it, and the receiving
systems outside the frame. The frame can be resized and collapsed; collapsed, the connections to the outside stay visible. **Find step**
in the toolbar jumps to a step or a receiver by its name. Choose a step and its properties open in a panel below the
canvas; choose the flow's frame or empty canvas and the panel shows the flow's own settings. Drag the separator, or use
its arrow keys, to change the panel's height, and minimize, maximize or restore it with its buttons. An endpoint opens in
its form with Open endpoint, a flow called with Open flow. The settings of the steps of modules and plugins come from the
node, so it needs the node running too.

To edit a flow, open `invoice-sync` and choose Edit. The button on a connection between two steps opens a menu: Insert
step here adds a step there, whose type you choose, such as `filter`, and whose settings you fill in below the canvas.
The toolbar's Add step inserts after the chosen step. Choose a step to move it up or down or delete it with the panel's
buttons, or, with the canvas focused, with the arrow keys and Delete; Undo (or Ctrl+Z) takes a change back. The
problems are found again after every change; Check lists them, and they do not stop Save. Save writes
`~/rail8-workspace/demo/flows/invoice-sync.yaml`, changing only the lines of what you changed and keeping its comments.
Commit it and deploy it as above. A flow written in a form the editor does not keep,
such as its steps on one line, opens read-only and says why.

While a flow is edited, the branches of a `route` and the endpoints of a `to` by prop are tables: Add a row, change a row's
values in place, move a branch up or down, remove a row, and rename an endpoint's value in its first column. With no step
chosen, the panel is a form of the flow's own settings, such as its `delivery.mode`, and Add a process adds a process
with its first step as a lane of its own. Choose a lane to rename its process, which renames every call of it too, or to
delete it once no step calls it; the panel of a step moves it to the end of another lane with Move to. The step types
offered by Insert step here or Add step also include Call a flow: choose `order-partner`, and the step sends to `order-partner-call`, the `direct`
endpoint whose address that flow serves. A flow whose address no endpoint of the package names gets one,
`call-<flow id>.yaml`, written before the step is added; Cancel leaves it in place. The connection's menu also marks where a
simulation starts and ends: with both marked in one list of steps, the start before the end, Open simulation takes a body, attachments, properties
and headers, and runs nothing. **New flow**, in the corner of the Flows card of `demo`'s **Artifacts**, asks for the flow's
title, such as `Audit`, and writes a new flow file with one step, such as `demo/flows/audit.yaml` arriving at `http-in`
and sending to `partner-domestic`, and opens it; the id and the file's name are made from the title, and it never writes
over an existing file.

The node migrates its database itself and serves `/health` on `localhost:8081`. Postgres is published on the host's
loopback port 5432; if that is taken, prefix the `up` with `RAIL8_PG_HOST_PORT=55432`. Without the key the node exits
with "the admin API on 0.0.0.0 is not loopback-only: it needs a token" (`docker compose logs rail8`). Its log
starts with a WARNING that `RAIL8_ADMIN_TLS=off` lets the admin API take credentials over plain HTTP: the stack publishes
that port on the host's loopback only.

## Every morning

Stop the UI (Ctrl+C) and go back to the repository root (`cd ..`), then run the commands below. The build starts with `clean`: a build after a pull must not keep what the pull removed.

```sh
git pull
./mvnw -B -ntp -q clean package -DskipTests -pl :rail8-node,:rail8-cli -am
(cd ui && npm ci)
export RAIL8_ADMIN_TOKEN=$(bin/rail8 key new)           # a new key each morning: a new shell has none, and the node refuses to start without one
[ -s ~/.rail8-secrets-key ] || { t=$(mktemp ~/.rail8-secrets-key.XXXXXX) && openssl rand -base64 32 > "$t" && ln "$t" ~/.rail8-secrets-key; rm -f "$t"; }
export RAIL8_SECRETS_KEY=$(cat ~/.rail8-secrets-key)   # the secret store's key, the same every morning
export RAIL8_TOKEN=$(cat ~/.rail8-deploy-token)         # the deploy account's token, made once by the first run
docker compose up -d --build --force-recreate           # the node restores the packages deployed before, from its git cache
```

Do not run `bootstrap` again: the database keeps the accounts, and the key only has to start the node. Without a
database from the first run, such as after `docker compose down -v`, start from "First run". The first of the two key
lines makes the file only on the morning it is missing; every other morning it leaves the file as it is.

### Systems and connections, once

An installation from before the demo's systems runs its demo with endpoints alone. The database, its messages and the
deployed packages stay; these commands, run once at the repository root after the morning's ones, give the account
`deploy` the two roles the environment's script needs, put the quickstart's environment in force and deploy the demo
with its systems. First, in the UI logged in as `owner`, open **Users**, choose Roles… on `deploy` and give it
`connection-administrator` and `secret-administrator`. Then copy the demo's two changed files into your working copy,
which the quickstart copied once, and commit them there:

```sh
deployed=$(git -C ~/rail8-workspace/demo rev-parse HEAD)   # the commit the node runs
cp examples/demo/flows/sftp-invoice.yaml examples/demo/flows/sftp-invoice.test.yaml ~/rail8-workspace/demo/flows/
git -C ~/rail8-workspace/demo add -A && git -C ~/rail8-workspace/demo commit -qm 'The demo names its systems'
deploy/quickstart/configure                                   # the connections and instance names of the demo's systems
bin/rail8 deploy demo HEAD --expect "$deployed"
```

### Systems out of the demo's folder, once

A working copy of the demo made while the demo still held a folder `systems/` holds it still, and a deploy refuses a
package that holds a system file: the systems and their connections are set in the environment, as above. If
`~/rail8-workspace/demo/systems` exists, delete it, commit and deploy, once, at the repository root:

```sh
deployed=$(git -C ~/rail8-workspace/demo rev-parse HEAD)   # the commit the node runs
rm -rf ~/rail8-workspace/demo/systems
git -C ~/rail8-workspace/demo add -A && git -C ~/rail8-workspace/demo commit -qm 'The systems are set in the environment'
bin/rail8 deploy demo HEAD --expect "$deployed"
```

### Step ids in the demo's flows, once

Every step of a flow has an id, which the editor gives it, and a node refuses a flow with a step that has none. A
working copy of the demo made before then holds flows without them. Copy the demo's flows into it, commit and deploy,
once, at the repository root. This replaces those flows with the demo's; to keep a flow you changed, open it in the
UI instead, choose Edit, which gives its steps ids, and Save.

```sh
deployed=$(git -C ~/rail8-workspace/demo rev-parse HEAD)   # the commit the node runs
cp examples/demo/flows/*.yaml ~/rail8-workspace/demo/flows/
cp examples/demo/greeting/greet.yaml ~/rail8-workspace/demo/greeting/
git -C ~/rail8-workspace/demo add -A && git -C ~/rail8-workspace/demo commit -qm 'Every step has an id'
bin/rail8 deploy demo HEAD --expect "$deployed"
```

### The router with branches in the demo's invoice flows, once

The demo's flows `invoice-sync` and `invoice-async` end in a router with branches, Domestic and Foreign, each with its
own mapping and send. A working copy of the demo made before then still routes them by a prop and sends by that prop; the node refuses such a
`route` with "a router no longer sets a prop: give it branches, each with its own steps, or set the prop with a setProp step
(type: setProp, prop, value or set) before the send by prop", so replace it as below, or by a `setProp` step.
Copy the two flows, their tests and the foreign invoice they test into it, commit and deploy, once, at the repository
root. This replaces those files with the demo's, and drops any edits of your own in them.

```sh
deployed=$(git -C ~/rail8-workspace/demo rev-parse HEAD)   # the commit the node runs
cp examples/demo/flows/invoice-sync.yaml examples/demo/flows/invoice-sync.test.yaml ~/rail8-workspace/demo/flows/
cp examples/demo/flows/invoice-async.yaml examples/demo/flows/invoice-async.test.yaml ~/rail8-workspace/demo/flows/
cp examples/demo/fixtures/foreign-invoice.xml ~/rail8-workspace/demo/fixtures/
git -C ~/rail8-workspace/demo add -A && git -C ~/rail8-workspace/demo commit -qm 'The invoice flows end in a router with branches'
bin/rail8 deploy demo HEAD --expect "$deployed"
```

### A package of your own, from endpoints to connections

A package of your own whose flows name endpoint files (`schemaVersion: 1`) moves with `rail8 migrate`. It rewrites each
flow and its tests in place at `schemaVersion: 2`, changing only the lines that name an endpoint, and keeps the endpoint
files: it deletes nothing. A flow whose send step chooses its receiver by a prop is kept as it is, and the command says
so. When a flow it moves calls a kept flow through `direct`, or a kept flow calls one it moves, it warns: move the kept flow
by hand, as `rail8 test` fails on the package until you do. Each step without an id gets one. Outside the package it writes the configuration's import files: a folder `base` with the endpoints' values, and one
for each environment an endpoint's override names. Each holds a system and a connection for each endpoint a flow sends
through or polls, named after the endpoint; secrets stay `secret://` references. At the repository root, with your
package in `~/rail8-workspace/orders`:

```sh
bin/rail8 migrate ~/rail8-workspace/orders --config ~/rail8-workspace/orders-config
git -C ~/rail8-workspace/orders diff                 # review what moved
```

To give a system a key and a name of your choice, write a map, one line per endpoint, such as
`partner-domestic: { key: acme/erp, name: ACME ERP }`, and give it with `--systems <file>`. Each system's file has a line
`# instanceName: …`: enter there the name of that system's instance in the environment, and remove the `#`. Then put the
folder `base` in force in the quickstart's environment, as the demo's configuration is, and commit and deploy the package
(`--expect none` when the node never ran it):

```sh
deployed=$(git -C ~/rail8-workspace/orders rev-parse HEAD)   # the commit the node runs
deploy/quickstart/configure ~/rail8-workspace/orders-config/base
git -C ~/rail8-workspace/orders add -A && git -C ~/rail8-workspace/orders commit -qm 'The flows name connections'
bin/rail8 deploy orders HEAD --expect "$deployed"
```

### Moving from the shared token, once

Until now the quickstart exported a fixed string as `RAIL8_ADMIN_TOKEN`, one shared token for everything. A node started with a
key from `bin/rail8 key new` answers the shared token with 401, so the database of yesterday, its demo deployed, moves
with these commands, in a terminal at the repository root. Nothing is deployed again and no data is lost:

```sh
export RAIL8_ADMIN_TOKEN=$(bin/rail8 key new)
[ -s ~/.rail8-secrets-key ] || { t=$(mktemp ~/.rail8-secrets-key.XXXXXX) && openssl rand -base64 32 > "$t" && ln "$t" ~/.rail8-secrets-key; rm -f "$t"; }
export RAIL8_SECRETS_KEY=$(cat ~/.rail8-secrets-key)
docker compose up -d --force-recreate
until curl -sf localhost:8081/health >/dev/null; do sleep 2; done
bin/rail8 bootstrap --admin owner --deploy-account deploy --token-file ~/.rail8-deploy-token \
  --role connection-administrator --role secret-administrator   # prints owner's password, once: keep it
export RAIL8_TOKEN=$(cat ~/.rail8-deploy-token)
```

Then stop the UI, start it again with the command of the first run, log in as `owner` and give the
roles as in "First run". From the next morning on, the steps above are all there is.

A pull that brings a database migration which clears the deployments, such as `deploy/postgres/V27__deploy_pool.sql`,
leaves the node with no package deployed: the migration deletes the deployment records and every package is deployed
again. You see it as `404 no endpoint at /http/invoice/async` from a call that worked before, and the Messages screen
stays empty. Check the packages with `curl -H "Authorization: Bearer $RAIL8_TOKEN" localhost:8081/admin/flows`,
which lists none. Deploy the demo again:

```sh
bin/rail8 deploy demo HEAD --expect none
```

A working copy of the mapping corpus made by an older checkout, `~/rail8-mapping-workspace`, is moved into the working
folder once, which keeps its edits: `mv ~/rail8-mapping-workspace ~/rail8-workspace/mapping-corpus`. The studio then
finds its mappings under `mapping-corpus/`, and nothing else reads the old folder.

A `~/rail8-workspace/mapping-corpus` made by an older checkout is a plain folder, which Packages does not list. Make it
the package `mapping-corpus` once, from the repository root; its first commit holds the folder as it is, with your edits:

```sh
cp mapping/corpus/package.yaml ~/rail8-workspace/mapping-corpus/
(cd ~/rail8-workspace/mapping-corpus && git init -q -b main && echo '* -text' > .gitattributes && git add -A && git commit -qm 'The mapping corpus')
```

Its mappings keep their paths, such as `mapping-corpus/mappings/order-id-copy`.

Then start the UI again with the command of the first run:
`cd ui && env -u RAIL8_TOKEN -u RAIL8_ADMIN_TOKEN RAIL8_WORKSPACE=$HOME/rail8-workspace npm run dev`.

If the node does not start after a pull, the database volume may be from an older checkout. `docker compose down -v`
removes this stack's database and the node's git cache; start again from `docker compose up`, then deploy the demo again.
Until the first production run the database is working state, and a schema change may need this rebuild. For example,
the schema change that adds the counts by status (V37) stops the start with `messages has no index messages_arrivals`
when an earlier start broke off in it. And the schema change that renames the partner to the party (V47) stops the start with
`the configuration holds parties stored under the kind partner, whose bindings name it: rebuild the database` when the
database holds a party: from the repository root run `docker compose down -v`, then `docker compose up -d --build`, and
deploy the demo again.

A package deployed by an older checkout can be listed FAILED after a pull when its endpoint files name an option the node
no longer takes. For example, an `http` in endpoint now names its `address` (`/in`, served at `localhost:8080/http/in`),
no longer a `host`, `port` or `path`. The node's restore keeps the package as it was deployed, and the working folder
keeps the old files: copy the changed ones over them, such as
`cp examples/demo/endpoints/http-in*.yaml ~/rail8-workspace/demo/endpoints/`, which drops any edits of your own in those
files, then commit them and deploy `demo` again as above.

## Seeing it work

```sh
curl -X POST --data-binary @examples/demo/fixtures/sample-invoice.xml -H 'Content-Type: application/xml' localhost:8080/http/in
```

The flow validates the invoice, keys it by `invoiceId` and routes it by currency: its router By currency takes the branch
Domestic for a CZK invoice, which maps it with XSLT and sends it to the domestic party, and the branch Foreign for any
other. The party's answer is the reply, the invoice as mapped: `<PartnerInvoice number="4711" currency="CZK">…`.

In the UI open **Messages**. It opens on the messages of the last hour, newest first: the invoice is the top row, with
its start, the flow `demo/invoice-sync`, the status Completed, its duration and its business key `invoiceId=4711`.
Above the list, the time range (the last 15 minutes, hour, 24 hours or 7 days), the flow and the status narrow it as soon
as they are chosen; a key name and value narrow it with **Search**, which also reads the list again up to now. Just above the list, a strip counts the messages the list shows by
status: the invoice is counted under Completed, and Failed shows 0. Choosing a count shows only the messages in that status;
choosing it again shows them all. Type `invoiceId` and `4711` and Search: only the invoice is left. Open it by its
id: its timeline lists the arrival and the steps `validate`, Extract a key, By currency › Domestic, `toDomestic` and
`domestic partner` (a step with no name in its flow file is shown by the title of its type), then the steps of the
branch Foreign as not taken by this message, and each step shows the payload it recorded. The same through the admin API:

```sh
auth="Authorization: Bearer $RAIL8_TOKEN"   # the account deploy, with the operator and message-bodies roles given in First run
from=$(date -u -d '1 hour ago' +%FT%TZ 2>/dev/null || date -u -v-1H +%FT%TZ)   # an hour ago, in UTC (GNU date, or macOS date)
curl -H "$auth" "localhost:8081/admin/messages?from=$from&to=$(date -u +%FT%TZ)"
# {"items":[{"id":"<id>","flow":"demo/invoice-sync","status":"completed","startedAt":"…","durationNanos":…,"keys":{"invoiceId":"4711"}}],"next":null}
curl -H "$auth" "localhost:8081/admin/messages?from=$from&to=$(date -u +%FT%TZ)&status=failed"   # the ones that failed: none
curl -H "$auth" "localhost:8081/admin/message-status-counts?from=$from&to=$(date -u +%FT%TZ)"   # {"completed":1,"failed":0,"running":0,"cancelled":0,"since":null}: by status
curl -H "$auth" "localhost:8081/admin/message-status-counts?from=$from&to=$(date -u +%FT%TZ)&key=invoiceId:4711"   # {"completed":1,…,"since":null}: the rows of the list with that key
curl -H "$auth" 'localhost:8081/admin/messages?key=invoiceId:4711'    # the messages with that key, at any time: {"items":[{"id":"<id>","flow":"demo/invoice-sync"}],"next":null}
curl -H "$auth" localhost:8081/admin/messages/<id>/steps/5/body       # the payload after step 5, domestic partner: the partner's answer
```

The list's statuses are completed, failed (parked after its retries, or a step of its latest run failed), running (an
at-least-once message queued, waiting for its retry or running) and cancelled (ended by an operator). A message is
listed by the start of its arrival, so a flow whose recording level is `errors` or `off` lists none.

A foreign invoice takes the branch Foreign: `curl -X POST --data-binary @examples/demo/fixtures/foreign-invoice.xml -H 'Content-Type: application/xml' localhost:8080/http/in`.
Its timeline lists the steps of the branch Domestic as not taken, then By currency › Foreign, `toForeign` and
`foreign partner`, and the payload after step 7 (`.../steps/7/body`) is the partner's answer: steps are numbered through
every branch, so a run's numbers skip the branch it did not take.

The flow `demo/invoice-async` takes the same invoice at least once: it answers `202` after saving it, and a worker sends it on.

```sh
curl -i -X POST --data-binary @examples/demo/fixtures/sample-invoice.xml -H 'Content-Type: application/xml' localhost:8080/http/invoice/async
```

In **Messages** choose the flow `demo/invoice-async`: the invoice is its top row, Completed once the worker has sent it to the
partner. Its timeline lists the arrival and the steps `validate`, Extract a key, By currency › Domestic, `toDomestic` and
`domestic partner`.

The flow `demo/sftp-invoice` takes a file dropped in the inbox of the stack's SFTP server (user `demo`, password `demo`). Drop one:

```sh
docker compose cp examples/demo/fixtures/inbox/invoice-4711.xml sftp:/home/demo/inbox/
```

The flow reads the inbox every 10 seconds (its `from.schedule`), so within about ten seconds the file is gone from the inbox
(`docker compose exec sftp ls /home/demo/inbox` lists nothing) and **Messages**, with the flow `demo/sftp-invoice` chosen, shows
the invoice as its top row, Completed, with its steps the arrival, `validate`, Extract a key, `toPartner` and `partner`. The
host key of the SFTP server is generated when the stack first starts and the node pins its fingerprint; the password is the
demo's, or `RAIL8_SFTP_PASSWORD` when it is exported before the first `up`.

The `demo/order-jq` flow turns a JSON order with a jq filter: it keeps the order's id and customer as `orderId` and
`customer`, adds up the items into `total`, and calls the flow `demo/order-partner` with the result, which sends it to the
partner.

```sh
curl -X POST --data-binary @examples/demo/fixtures/sample-order.json -H 'Content-Type: application/json' localhost:8080/http/order
```

The reply is the party's echo of what it was sent: `{"orderId":42,"customer":"Acme Corp","total":50}`. In the UI's
**Messages** the order is the top row of the flow `demo/order-partner`, the flow it called, and the row below it is the
order of `demo/order-jq`. Choose the flow `demo/order-jq` and open the message:
its timeline lists the arrival and the steps `pick` and `partner`, and the payload `pick` recorded is that JSON. The same
through the admin API, which finds a step by its `id` in the flow file, not by its name (`pick` is `a00001` in
`flows/order-jq.yaml`): `curl -H "$auth" 'localhost:8081/admin/messages?flow=demo/order-jq&step=a00001'` gives its `<id>`.

## Change a mapping and see it

The flow `demo/greet` maps a JSON person to an XML greeting with the studio's mapping
`demo/greeting/mappings/greeting`, keys the message by the person's name and answers with the greeting. The flow, its test, its mapping and the schemas the
mapping reads lie together in the folder `greeting` of the package, whose namespace is `urn:rail8:demo:greeting`. Send it a person from an HTTP client, such as Bruno or Postman:

| | |
| --- | --- |
| Method | `POST` |
| Address | `http://localhost:8080/http/greet` |
| Header | `Content-Type: application/json` |
| Body | `{"name": "Ann", "city": "Brno"}` |

The same with `curl`:

```sh
curl -X POST -H 'Content-Type: application/json' --data '{"name": "Ann", "city": "Brno"}' localhost:8080/http/greet
```

The reply is the greeting:
`<?xml version="1.0" encoding="UTF-8"?><Greeting><Name>Ann</Name><City>Brno</City><Text>Hello, Ann</Text></Greeting>`.
The node's data port, 8080, checks no caller yet: whoever reaches it can send to every flow.

1. Open the mapping. In **Packages** open `demo` and choose its **Artifacts** tab. In the tree, the folder `greeting`
   shows its namespace `urn:rail8:demo:greeting`; in it, under `mappings`, choose `greeting` (or press Ctrl+K, ⌘K on a
   Mac, type `greeting` and choose `demo/greeting/mappings/greeting.mapping.json`). It opens in the mapping studio.
2. Change it. Choose the **Definition** tab and **Edit**, then the field `Text` in the target message on the right. The
   canvas below shows how `Text` is made: the constant `Hello, ` and the source field `name`, joined by `concat`. Choose
   the gear on the `constant` box, change **Value** to `Hi, ` (with the space at its end) and **Apply**. **Save**.
3. Commit and deploy it. In the `demo` tab choose **Commit…**, write a message, such as `Greet with Hi`, and choose
   **Commit and deploy**. The dialog checks the commit on the node and shows that it swaps `demo/greet`; choose
   **Deploy**, then **Close** once it says that the node runs the new commit.
4. Send the same request again. The reply now ends `<Text>Hi, Ann</Text></Greeting>`. In **Messages** choose the flow
   `demo/greet`: the newest row is this message. Open it by its id: its steps are the arrival, `greeting` and
   Extract a key, which keys it `name` `Ann`, and the payload after `greeting`, which its size in the step's row or the Payloads card
   opens, is the greeting with `Hi, Ann`.

A working copy of the demo in `~/rail8-workspace/demo` made before this flow came, or before its files moved into the
folder `greeting`, gets them with these commands from the repository root. They copy the flow's files in, take the
flow's files out of `flows/`, `mappings/` and `structures/` where an older copy had them, and leave the copy's other
files as they are:

```sh
(cd examples/demo && tar cf - endpoints/http-in-greet.yaml greeting fixtures/person.json fixtures/not-json.txt) | tar xf - -C ~/rail8-workspace/demo
(cd ~/rail8-workspace/demo && rm -f flows/greet.yaml flows/greet.test.yaml mappings/greeting.mapping.json structures/greeting/greeting.xsd structures/greeting/person.schema.json && { rmdir -p structures/greeting mappings 2>/dev/null || true; })
```

Then commit and deploy them from **Packages** as in step 3, where the dialog shows that the commit adds `demo/greet`,
or swaps it when the copy ran it already.

## Users

The UI runs in session mode: you log in as a person, and every call to the node is that person's. `bootstrap` made the
first administrator, `owner`. **Users**, under Administration, lists every user with their kind, roles, status, live
sessions and tokens; a row opens to show who granted each role and how. New user creates a person, whose first password
shows once, or a technical account, which has tokens only. Roles… gives and takes roles; Block, Reset password and End
sessions act on one user. An administrator holds no other role unless it is given, so give yourself the roles the other
screens need, such as developer and operator. A change the node refuses, such as blocking yourself or taking the
administrator role from the last administrator, shows the node's reason. Users are never deleted; `docker compose down -v`
removes them with the database.

The emergency key you export each morning is for the case that every administrator is locked out: `bin/rail8 user add
<name> --role administrator` makes a new one with it, and prints that person's first password once.

**My tokens**, under Account, issues a token for the command line: its name, the days it holds and your password again.
The token shows once; `bin/rail8` sends it from `RAIL8_TOKEN`. Revoke ends one at once. New token… in a technical
account's row of Users issues that account's tokens. **Tokens**, under Administration, shows the longest life a token may
have, which Change… sets for the whole installation, and every user's tokens that expire within 14 days.
**Audit**, under Administration, lists who did what, newest first, narrowed by user, action and time; Export CSV saves
the rows the filters keep as a file.

## Stop

```sh
docker compose down      # keeps the database and the node's git cache in their volumes
docker compose down -v   # also removes them: the next start is empty, deploy the demo again
```

Both run without the secret store's key. `~/.rail8-secrets-key` stays: the next empty database takes the same key.

Ctrl+C stops the UI.

## Notes

`bin/rail8 deploy <repository> <commit|ref> --expect <commit|none|any>` asks the node to deploy that commit of the
repository of that name in the working folder, which the node reads as `file:///workspace/`, over the state `--expect`
names: the commit the node runs, `none` when it runs no such package, or `any` to replace whatever it runs. It sends the
token and prints the node's answer, or exits non-zero on a refusal. `--check` checks the commit, answers the state as
`replaces`, and deploys nothing; `RAIL8_ADMIN` (default `http://localhost:8081`) points it at another node. A repository in the working folder is a full clone with its own `.git` folder: the node
cannot read a git worktree, or a copy whose `.git` points outside the folder. The `.gitattributes` holding `* -text`
keeps git from changing line endings, so the node deploys the bytes you saved.

The `echo` service is the demo's partner: `deploy/quickstart/PartnerEcho.java` on `localhost:8090`, answering every path
with the body it was sent. The `sftp` service is the SFTP server of `demo/sftp-invoice`; its `sftp-keys` one-shot makes the
host key at the first start. The fuller stack, [`deploy/compose/`](../deploy/compose/README.md), also has Valkey
and, with `--profile kafka`, Kafka.
