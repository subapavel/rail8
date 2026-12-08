# The gate stack (`deploy/compose`)

A demo stack for GATE checks 1-2 (D-085), not production: the node runs `RAIL8_ENV=dev`. Services: `postgres`, `valkey`
(persistence off), `sftp-keys` (one-shot: the SFTP host key), `sftp`, `netns` (holds the published ports and the network namespace of the node and the echo), `rail8` (the node), `echo` (the demo's partner),
`deploy` (one-shot, profile `deploy`: `rail8 deploy rail8 HEAD --check` reads the state the pool records, then `rail8 deploy rail8 HEAD --expect` it), `clickhouse` (the copy of message history the node's feed ships to; the node does not wait for it), and `kafka` (KRaft, the optional event-broker add-on) under the
`kafka` profile, off by default and not wired: a plain `up` does not start it.

```sh
./mvnw -B -ntp -q clean package -DskipTests -pl :rail8-node,:rail8-cli -am   # the jars the node image and `deploy` use, with the engines they need
cd deploy/compose
export RAIL8_ADMIN_TOKEN=$(../../bin/rail8 key new)    # the node's emergency key, required: compose refuses to start without it
[ -s ~/.rail8-stack-secrets-key ] || { t=$(mktemp ~/.rail8-stack-secrets-key.XXXXXX) && openssl rand -base64 32 > "$t" && ln "$t" ~/.rail8-stack-secrets-key; rm -f "$t"; }
export RAIL8_SECRETS_KEY=$(cat ~/.rail8-stack-secrets-key)   # the secret store's key, made once and kept: required, as the token
docker compose up -d --build                           # returns once the node is healthy
../../bin/rail8 bootstrap --admin admin --deploy-account deploy --token-file ~/.rail8-stack-token \
  --role connection-administrator --role secret-administrator   # prints the administrator's password, once
export RAIL8_TOKEN=$(cat ~/.rail8-stack-token)         # the deploy account's token: it deploys, and reads the deployed packages
../quickstart/configure                                # the environment: the connections and instance names of the demo's systems
docker compose run --rm deploy                         # exits 0 after the demo is deployed
curl -H "Authorization: Bearer $RAIL8_TOKEN" localhost:8081/admin/packages
curl -X POST --data-binary @../../examples/demo/fixtures/sample-invoice.xml localhost:8080/http/in   # flow invoice-sync: the reply is the ACK
curl -X POST --data-binary @../../examples/demo/fixtures/sample-invoice.xml localhost:8080/http/invoice/async   # flow invoice-async: 202 after the durable save
curl -s localhost:8081/health | jq .feed                # the feed of message history to ClickHouse: history OK
docker compose --profile kafka up -d kafka             # optional: the event-broker add-on
docker compose --profile history --profile kafka down -v   # stop and remove every volume; without the key: RAIL8_SECRETS_KEY=x docker compose ... down -v
```

Postgres runs `postgres:18.6` with its volume at `/var/lib/postgresql` (D-129). A `pg-data` volume made by the earlier
`postgres:17.11` cannot be reused (the 18 image refuses to start on it): run `docker compose --profile history --profile kafka down -v` once
before the first `up` after the upgrade; it deletes every volume of this demo stack (database, the node's git cache and packages, SFTP keys and files, ClickHouse).

A stack that was started before the rename to Rail8 (2026-11-15, D-148) needs the same once, with `--remove-orphans` added, before the first
`up`: `docker compose --profile history --profile kafka down -v --remove-orphans`. Its `pg-data` volume holds the role and the database of
the former name and Postgres initialises only an empty volume, so the node cannot log in although `pg_isready` passes
(`docker compose logs postgres` shows the refused login). And the node's service was renamed, so the old node container is an orphan: a plain
`down -v` leaves it, and while it exists it keeps its volumes in use. The old node-data volume is no longer declared in this file and stays
after that: `docker volume ls` shows it under the former name, `docker volume rm` removes it.

- The package: the node reads this checkout as the git repository `rail8` (the repository's root mounted read-only at
  `/repos/rail8`, `RAIL8_GIT_BASE=file:///repos/`) and deploys its folder `examples/demo` (`RAIL8_GIT_PATH`). `deploy` deploys
  the checkout's `HEAD`: a change to the demo is deployed once it is committed, by `docker compose run --rm deploy`. The checkout
  needs its full history and its own `.git` folder: a shallow clone or a `git worktree` of Rail8 cannot be deployed from.
  The node fetches every ref of what it reads, so a checkout with many branches makes a slow first deploy: `RAIL8_STACK_REPO`,
  the path of a bare copy of the history to deploy from, is mounted in its place (`ci/check stack` gives it one commit's history).
- Admin API and `/health`: `localhost:8081`, plain HTTP under `RAIL8_ADMIN_TLS=off` on the node and on `deploy`, which calls
  `http://rail8:8081` (the node logs a WARNING at its start): the port is published on the host's loopback only. A node other
  hosts reach is given `RAIL8_ADMIN_TLS_CERT` and `RAIL8_ADMIN_TLS_KEY` in place of `off`; the image's health check,
  `/opt/rail8/health.sh`, then asks `/health` over HTTPS. The node's HTTP port, shared by every inbound HTTP endpoint: `localhost:8080`; the demo's http-in at `/http/in`, its async door `http-in-async` at `/http/invoice/async` (answers 202).
- Installation: `RAIL8_INSTALLATION` is the installation's name, which a node requires: this stack sets `stack`.
- Postgres password: `RAIL8_PG_PASSWORD` (default `rail8`).
- A secret mounted as a file: each variable the store's first start imports can be given as the path of a file that holds
  it, the variable's name with `_FILE` added (`docs/ARCHITECTURE.md`, part 10). The stack gives the SFTP host key's
  fingerprint this way:

  ```yaml
  environment:
    RAIL8_SECRET_SFTP_HOST_KEY_FILE: /sftp-fingerprint/host-key.fingerprint   # read once, by the import, one line end dropped
  volumes:
    - sftp-fingerprint:/sftp-fingerprint:ro
  ```
- SFTP: user `demo`, password `RAIL8_SFTP_PASSWORD` (default `demo`), directory `inbox` (the flow `sftp-invoice` reads `/inbox` every
  10 s, its `from.schedule`, and deletes a file once it has saved it). The one-shot `sftp-keys` generates an RSA host key (3072 bits; the node's SFTP client does not offer ed25519) into the
  `sftp-hostkeys` volume on the first start (never replaced) and writes its public fingerprint to `host-key.fingerprint` in the separate volume
  `sftp-fingerprint`, the only one the node mounts (read-only, no host key reaches it); the
  node's first start imports that file as `sftp-host-key` and `RAIL8_SECRET_SFTP_PASSWORD` as `sftp-password`.
  Nothing secret or generated is in the repo. The fingerprint:

  ```sh
  docker compose exec sftp ssh-keygen -l -f /etc/ssh/ssh_host_rsa_key      # the server's own view; the node reads the same
  ```

  Drop a file into the inbox (it reaches the echo transformed; `docker compose logs echo`):

  ```sh
  docker compose cp ../../examples/demo/fixtures/inbox/invoice-4711.xml sftp:/home/demo/inbox/
  # or over SFTP from the sftp container: docker compose exec sftp sftp demo@localhost (password above), then: put <file> inbox
  ```

## The secret store

The store's key is required: a node without it refuses to start, and compose refuses to start the stack. Every node of
an installation takes the same key, the base64 of 256 random bits (`openssl rand -base64 32`), as `RAIL8_SECRETS_KEY_FILE`
(preferred) or `RAIL8_SECRETS_KEY`; this stack passes `RAIL8_SECRETS_KEY` from the shell, as above. It is never the
journal's key. What the store holds is sealed in Postgres under that key, and Postgres never holds the key.

- **The store is the only source of a secret.** The first node that joins an empty store imports its `RAIL8_SECRET_<NAME>`
  variables, each as `<name>` in lower case with `_` as `-`, and `RAIL8_GIT_USER` with `RAIL8_GIT_TOKEN` as `rail8.git`.
  After that no variable is read: a value changed later is entered in the store (`/admin/secrets`), or the stack starts
  again after `docker compose down -v`. A node that finds such a variable set logs one WARNING naming it.
- **The git token is `rail8.git`.** The git cache reads the pool's git credentials from the store only, for each fetch,
  and sends them to an `https://` base only. A new token is entered as `rail8.git` (`POST /admin/secrets/rail8.git` with
  `{"kind": "credentials", "user": ..., "password": ...}`), and every node fetches with it without a restart;
  `docs/DEPLOY-FROM-GIT.md` says how. `GET /admin/secrets` shows whether `rail8.git` is set.

- **A lost key loses every secret.** Back the key up apart from the database and its backups: a backup of the database
  without the key holds nothing that can be read.
- **It protects a database at rest, not access to the server.** Whoever reads a node's memory, its environment or the file
  of its key reads every secret. The store is not a vault.
- **Whoever deploys can reach every secret**: a flow names any secret by its name, and its code can send the value anywhere.
- **The limits**: 1,000 secrets and 16 MiB of sealed values; a plain value of 32 KiB, a user of 256 characters, a password
  of 4,096 characters; a name of 128 characters, `[a-z0-9][a-z0-9._-]*`, never under `rail8.` but `rail8.git`.
- **After a lost key.** A node with rows that no key opens refuses its start. Stop every node, run `delete from secrets;
  update secret_store set generation = generation + 1, stamp = floor(random() * 9.2e18)::bigint;`, start every node with a
  new key, and enter each secret again. The uses stay, and the list shows each name as missing, with its users.
- **Changing the key** takes two rolls of the nodes; `docs/SECRET-STORE.md` says how.
