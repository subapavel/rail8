# The UI's server

`bin/rail8-ui` serves the UI outside development: the screens that `npm run build` writes to `ui/dist`, the login, and
the `/admin` requests of a logged-in person, which it passes on to a node's admin API with that person's own session. It
holds no token and no working folder. Packages and the editors of the working folder are on the development server
(`npm run dev`), which stays as it is.

```sh
cd ui && npm ci && npm run build && cd ..
RAIL8_UI_ORIGIN=https://ui.example.org \
RAIL8_UI_TLS_CERT=/etc/rail8-ui/certificate.pem RAIL8_UI_TLS_KEY=/etc/rail8-ui/key.pem RAIL8_UI_HOST=0.0.0.0 \
RAIL8_ADMIN_URL=https://node.internal:8081 bin/rail8-ui
```

`npm run serve` in `ui/` builds and starts it in one go. It needs Node 22.19 or newer and no npm package at run time:
the build compiles the server to `ui/server-build`. It runs under Node's permission model, which may read
`ui/server-build`, `ui/dist` and the files its variables name, and nothing else; it writes no file and starts no
process.

## Variables

| Variable | Meaning |
| --- | --- |
| `RAIL8_UI_ORIGIN` | Required. The one origin browsers open, `https://host` or `https://host:port`, with no path and no closing `/`. |
| `RAIL8_UI_HOST`, `RAIL8_UI_PORT` | Where it listens: `127.0.0.1` and `8443` by default. The host is an IP address or `localhost`. |
| `RAIL8_UI_TLS_CERT`, `RAIL8_UI_TLS_KEY` | PEM files, at most 64 KiB each, read once at the start: the certificate first, then its chain in order; the key unencrypted and the first certificate's. With them it serves HTTPS only, TLS 1.2 at least. A new certificate takes a restart, which logs nobody out. |
| `RAIL8_UI_TLS=off` | States that what stands in front serves the origin's HTTPS, and that the network from it to this listener is protected another way. It logs a WARNING at the start. |
| `RAIL8_UI_HSTS=on` | Sends `Strict-Transport-Security: max-age=31536000` on every answer. Unset, none is sent. |
| `RAIL8_ADMIN_URL` | The node's admin API, `http://127.0.0.1:8081` by default: an origin only, with no path, query or user. A plain `http://` URL to a host other than loopback needs `RAIL8_ADMIN_TLS=off`. |
| `RAIL8_ADMIN_TLS=off` | States that the network to the node is protected another way. It logs a WARNING at the start. |
| `RAIL8_ADMIN_CA` | A PEM file of the certificates to trust for an `https://` node in place of Node's default list. |

It does not start, and writes one line on stderr that names the variable and never its value, when:
- a variable has a value other than those above;
- `RAIL8_TOKEN`, `RAIL8_ADMIN_TOKEN` or `RAIL8_WORKSPACE` is set: this server holds no token and no folder;
- Node was started with a flag of its own or a `NODE_` variable other than `NODE_ENV` and `NODE_VERSION`;
- `ui/dist` is missing.

## The three ways to HTTPS

Browsers always open the origin over HTTPS, and the session's cookie is `__Host-rail8-session`. The listener's rule is
the node admin port's rule:

1. **Its own certificate.** `RAIL8_UI_TLS_CERT` and `RAIL8_UI_TLS_KEY` set: it serves HTTPS itself, on any host.
   The certificate should name the origin's host; it logs a WARNING when it does not, and from 14 days before the
   certificate ends.
2. **A proxy on the same machine.** No certificate, a loopback host: it serves plain HTTP, and the proxy serves the
   origin's HTTPS.
3. **A proxy elsewhere.** No certificate, another host, and `RAIL8_UI_TLS=off`: the network between the proxy and this
   listener must be protected another way.

Give the UI a host name of its own and serve nothing else on it: not another installation's UI, and not a development
service. Each installation's UI has its own host name.

## Behind a proxy

- Pass the path and the query exactly as the browser sent them, at the root of the origin. A proxy that rewrites
  paths, or serves the UI under a prefix, is not supported; this server refuses a path that is not written plainly.
- Give the proxy a read timeout of at least 660 s. A deploy that fetches from git can take 10 minutes at the node; this
  server waits 660 s for it, then answers 504, and the node may still finish it.
- Limits by client, and a record of callers' addresses, belong to the proxy. This server reads no caller's address
  and no `Forwarded` or `X-Forwarded-*` header, and it keeps no access log; the node's audit records who did what.
  Its own limits count all callers together: 1,024 connections, 16 calls to the node for logins and 64 for the rest.
- The proxy need not compress. This server compresses the screens' text files once at its start, Brotli and gzip,
  and sends the form the browser's `Accept-Encoding` names, with `Vary: Accept-Encoding`; pass that header on as the
  browser sent it. It compresses no answer of the node.
- Set `RAIL8_UI_HSTS=on` only when the origin's host name serves nothing else to browsers over plain HTTP: browsers
  then refuse plain HTTP to that host, with any port, for a year.

## Instances and the node

- Every instance behind one origin runs the same build of the UI: a page loaded from one instance asks another for its
  files.
- Instances keep no state. Any of them answers any request, and a restart logs nobody out.
- The server is given one node, `RAIL8_ADMIN_URL`.

This server is not yet meant for an installation shared by several people or several nodes; what that needs is tracked
in the repository's issues.

## Health and stopping

`GET /live` answers 200 `{"status":"UP"}` without calling the node. On `SIGTERM` it takes no new connection, gives the
requests in flight 10 s, then closes every connection and exits 0. It logs JSON lines on stdout: its start and stop,
its warnings, a failed call to the node with the node's host and the error's code, and the 1st, 10th, 100th and so
on of each of its own refusals.
