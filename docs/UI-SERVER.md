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

`bin/rail8-ui` finds `node` on the caller's `PATH` and starts it with an environment that holds only the variables of
the table below that are set, `RAIL8_TOKEN`, `RAIL8_ADMIN_TOKEN` and `RAIL8_WORKSPACE` (which stop the start), and
`NODE_ENV`. Nothing else of the caller's environment reaches Node: not `PATH`, `HOME`, `NODE_OPTIONS` or any other
variable. It resolves each file that `RAIL8_UI_TLS_CERT`, `RAIL8_UI_TLS_KEY` and `RAIL8_ADMIN_CA` name to its
canonical path, without symbolic links, and passes on that path, so a certificate may be named through a link. Node's
flags are `--permission` and one `--allow-fs-read` for each folder and file above, by its canonical path, and no
other.

## Variables

| Variable | Meaning |
| --- | --- |
| `RAIL8_UI_ORIGIN` | Required. The one origin browsers open, `https://host` or `https://host:port`, with no path and no closing `/`. |
| `RAIL8_UI_HOST`, `RAIL8_UI_PORT` | Where it listens: `127.0.0.1` and `8443` by default. The host is an IP address or `localhost`. |
| `RAIL8_UI_TLS_CERT`, `RAIL8_UI_TLS_KEY` | PEM files, at most 64 KiB each, read once at the start: the certificate first, then its chain in order; the key unencrypted and the first certificate's. With them it serves HTTPS only, TLS 1.2 at least. A new certificate takes a restart, which logs nobody out. |
| `RAIL8_UI_TLS=off` | States that what stands in front serves the origin's HTTPS, and that the network from it to this listener is protected another way. It logs a WARNING at the start. |
| `RAIL8_UI_HSTS` | `on` sends `Strict-Transport-Security: max-age=31536000` on every answer; `retire` sends `max-age=0`, which makes a browser drop the policy (see [Turning HSTS off](#turning-hsts-off)). Unset, none is sent. |
| `RAIL8_UI_REDIRECT_PORT` | Only with `RAIL8_UI_TLS_CERT`: a second port, on `RAIL8_UI_HOST`, that sends browsers opening plain HTTP to the origin. Unset, there is none. |
| `RAIL8_ADMIN_URL` | The node's admin API, `http://127.0.0.1:8081` by default: an origin only, with no path, query or user. A plain `http://` URL to a host other than loopback needs `RAIL8_ADMIN_TLS=off`. |
| `RAIL8_ADMIN_TLS=off` | States that the network to the node is protected another way. It logs a WARNING at the start. |
| `RAIL8_ADMIN_CA` | A PEM file of the certificates to trust for an `https://` node in place of Node's default list. |

It does not start, and writes one line on stderr that names the variable and never its value, when:
- a variable has a value other than those above;
- `RAIL8_TOKEN`, `RAIL8_ADMIN_TOKEN` or `RAIL8_WORKSPACE` is set: this server holds no token and no folder;
- `RAIL8_UI_REDIRECT_PORT` is set without a certificate of its own, is the port of `RAIL8_UI_PORT`, or cannot be bound;
- Node was started with flags other than exactly those `bin/rail8-ui` gives, or with a `NODE_` variable other than
  `NODE_ENV` and `NODE_VERSION`;
- `RAIL8_UI_TLS_CERT`, `RAIL8_UI_TLS_KEY` or `RAIL8_ADMIN_CA` does not name a file by its canonical path, which
  `bin/rail8-ui` gives, or the path holds `*`;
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

## The redirect from plain HTTP

With its own certificate the server can also answer a browser that opens `http://` on the UI's host name: set
`RAIL8_UI_REDIRECT_PORT`, usually to 80. That second listener serves plain HTTP on `RAIL8_UI_HOST` and:

- answers `GET` and `HEAD` with `308 Permanent Redirect` to the same path and query on `RAIL8_UI_ORIGIN`. The
  destination is the origin of the configuration, never the request's `Host`, so it sends nobody to another host;
- answers every other method with 405 `method-not-allowed` and `Allow: GET, HEAD`. Such a request has already crossed
  the network unprotected, with its body; it is refused, not passed on to HTTPS;
- answers a path that is not written plainly, or that this server refuses (see "The paths it takes"), with 400
  `bad-path`;
- reads nothing of a request but its method and its path: no cookie, no other header, no body. It calls nothing, keeps
  nothing, and closes the connection after each answer;
- has the listener's limits: 1,024 connections, a head of 16 KiB in 10 s, a request in 30 s. Its answers carry the
  headers of every answer of this server, but never `Strict-Transport-Security`, whatever `RAIL8_UI_HSTS` says:
  browsers ignore it over plain HTTP.

A port below 1024 needs the right to bind it. In a container, publish the host's port 80 to a higher
`RAIL8_UI_REDIRECT_PORT`, such as 8080; on a host, give the service that right, for example systemd's
`AmbientCapabilities=CAP_NET_BIND_SERVICE`. Behind a proxy there is no second listener: the proxy answers plain HTTP.

The redirect still lets a browser's first request go out in plain HTTP. `RAIL8_UI_HSTS=on` makes a browser that has
once seen the origin over HTTPS go straight to HTTPS for a year.

Give the UI a host name of its own and serve nothing else on it: not another installation's UI, and not a development
service. Each installation's UI has its own host name.

## The paths it takes

One grammar of paths holds for what stands in front, this server and the node. A path must be written as the URL
parser writes it: no `\`, no `.` or `..` segment, and no empty segment but the root's. Under `/admin` a path is
segments of unreserved characters (`A`-`Z`, `a`-`z`, `0`-`9`, `-`, `.`, `_`, `~`) and percent-encoded bytes that decode
as UTF-8; a percent-encoding of `/`, `\`, `%`, a control character or a dot segment, an empty segment (a closing `/`
among them), and any other character is 400 `bad-path`, before anything is sent to the node. The path alone decides
the route: the query is read apart from it, passed on to the node as it came, and never read for routing.

## Behind a proxy

- Pass the path and the query exactly as the browser sent them, at the root of the origin, and paths of the grammar
  above unchanged: no decoding of a percent-encoded byte, no merging of slashes, no removal of dot segments. A proxy
  that rewrites paths, or serves the UI under a prefix, is not supported.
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

## Turning HSTS off

A browser that has seen `RAIL8_UI_HSTS=on` refuses plain HTTP to the UI's host name, with any port, and lets nobody past
a certificate error there, until a year after the last answer it had from the origin. Unsetting the variable changes
nothing for such a browser. To give the host name back to plain HTTP:

1. Set `RAIL8_UI_HSTS=retire`, and keep serving the origin over HTTPS with a valid certificate. Every answer then
   carries `Strict-Transport-Security: max-age=0`, and a browser drops the policy at its next request to the origin.
2. Keep it so for a year after the last answer sent with `on`: a browser that does not open the origin in that time
   drops the policy by itself at its end.
3. Only then serve plain HTTP on that host name, let the certificate lapse, or unset `RAIL8_UI_HSTS`.

The redirect from plain HTTP sends no `max-age=0`, and needs none: a browser that still holds the policy turns
`http://` into `https://` before it sends anything, so it never asks the redirect, and over plain HTTP a browser
ignores the header anyway. A browser that does reach the redirect is sent to the origin, whose answers carry it.

`retire` takes back only what this server sent. An `includeSubDomains` sent by the domain above the UI's host name is
taken back by that domain's own site sending `max-age=0`, and a preloaded domain by its owner's request to leave the
list.

## `includeSubDomains` and preloading

This server sends `Strict-Transport-Security` with `max-age` alone. `includeSubDomains` and `preload` are the operator's
to set, because each decides about host names other than the UI's:

- `includeSubDomains` makes browsers refuse plain HTTP to every name under the host that sent it. Under the UI's own
  host name, which serves nothing else, it adds nothing; sent from the domain above it, it binds every service of that
  domain. Set it on the domain's own site, once every name under the domain serves HTTPS only.
- Preloading puts a domain into the list that browsers ship, so that even a browser's first request goes over HTTPS. It
  is asked for a registrable domain as a whole, such as `example.org` and not `ui.example.org`, with `includeSubDomains`
  and `preload` sent by that domain's own HTTPS site, and leaving the list takes as long as browsers take to ship a new
  one. It is the domain owner's decision, for every service of the domain; the UI's host name is then covered with the
  rest.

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
