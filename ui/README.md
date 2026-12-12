# Rail8 web application

The frame has a side menu of the screens in their groups and a row of workspace tabs under the header. Ctrl+B (Cmd+B on macOS) collapses the menu to its icons, and it collapses by itself below 1280 px wide. Choose a screen in the menu, or press Ctrl+K (Cmd+K on macOS), to open it or switch to an open tab. Screens follow `docs/UI-PATTERNS.md`. The shell discovers each module through its `module.tsx`. Each editor owns its working copy until its tab closes. Right-click a tab, or press the menu key or Shift+F10 on it, to close it, the others, those to its left or right, or all but the pinned ones, and to pin or unpin it. When tabs about to close have unsaved changes, the shell asks once whether to save them; an editor tells it through `unsaved`, which also saves them. The button with three dots at the end of the row lists the tabs that do not fit.

## Development

Use Node 22.19 or newer and run these commands from `ui/`.

```sh
npm ci
npm run dev
```

On Windows, run Vite with native Node.js and Git for Windows, and run the Rail8 node in Docker. The UI tests also need `openssl` on `PATH` and permission to create file and directory symbolic links. Windows Developer Mode grants that ability to a regular user.

Open `http://localhost:5173`. If another application uses this port, set `RAIL8_UI_PORT` to `5175` before starting Vite and open `http://localhost:5175`. Set `RAIL8_WORKSPACE` to the directory of packages to inspect or edit. The Packages screen runs the `git` on the PATH of the Vite server, which must be 2.30 or newer. Set `RAIL8_ADMIN_URL` to the node's admin origin (default `http://127.0.0.1:8081`). With a token in the environment of the Vite server, `RAIL8_TOKEN` or else `RAIL8_ADMIN_TOKEN`, the UI runs in token mode: no login, and every call to the node is the token's. Without one it runs in session mode: the page asks for a name and a password, and every call to the node carries that user's session. The Vite server listens on loopback only, in both modes. The page shows nothing until `GET /session` answers, so in either mode the node must be running. The Vite server does not start for a plain `http://` URL to a host other than loopback (`localhost`, `127.0.0.0/8` or `[::1]`) unless `RAIL8_ADMIN_TLS=off` states that the network to the node is protected another way. For an `https://` URL it trusts Node's default CA list, or, when `RAIL8_ADMIN_CA` names a PEM file of certificates, those certificates only. Setting `RAIL8_READ_ONLY=true` makes the file editors read-only.

Lock in a package's Dependencies tab uses the CLI jar of this checkout. Build it from the repository root with JDK 25 and `.\mvnw.cmd -pl :rail8-cli -am package -DskipTests` on Windows (with Git for Windows' `bash` on `PATH`) or `./mvnw -pl :rail8-cli -am package -DskipTests` on Unix. The UI launches the jar directly with Java on Windows and through `bin/rail8` on Unix. Set `RAIL8_CLI` to use another CLI executable. The quickstart instructions cover starting a node. The production build produces static assets under `dist/`; serving those assets also requires the application's HTTP routes.

## Presentation

Use Ant Design 6 for navigation, controls, forms, dialogs and status feedback. ProTable fits file listings and monitor results. The owner approved the exact ProComponents v3 prerelease pinned in the lockfile for its Ant Design 6 peer support. The frame is ProLayout with Rail8's own tab lifecycle, and each screen draws its page in PageContainer through `Page`. `npm run pictures` takes the pictures of the frame into `docs/ui/frame/`, which git ignores; the current set is the branch `pictures`.

`Rail8Theme` configures the Ant application context, English locale, compact theme and component size. The theme initially follows the OS preference. The switch stores the chosen mode in `rail8.theme`. Use `theme.useToken()` in components and `var(--ant-...)` in CSS. Both graph editors keep their React Flow layouts. The virtualized schema pane uses native table rows and token-styled field buttons to limit rendering work while scrolling.

### Migration inventory and sequence

| Area | Presentation | Behavior under test |
| --- | --- | --- |
| Shell and Home | Responsive sidebar, registered shortcuts, workspace tabs | Navigation order, focus, close guards, child tabs and empty workspace |
| Monitoring | Cursor-paged message list, status filters, attempt timeline and payloads that open in their rows | Admin reads, counts, retained payload limits and restart |
| Endpoints | File list, schema-driven settings and raw JSON controls | Read-only access, validation, environments and conditional YAML writes |
| Flows | File list, framed React Flow diagram, connection actions and resizable bottom properties | Selection, process calls, edits, undo, validation and save conflicts |
| Mappings | List and creation, Overview, Definition, Signature, Functions and Test | Working copies, ETags, structure selection, compile diagnostics and engine runs |

The migration introduces the theme first, then converts the shell and lists, the editors and finally their browser checks. Domain operations stay in the existing API clients, working-copy stores and file middleware. A future monitoring chart can consume a supported aggregate from the admin API. The current screen displays its actual status counts directly.

### Ant Design tooling

The official CLI includes the Ant Design skill and MCP server. From the repository root, verify the project skill with `npx --yes @ant-design/cli@6.7.1 setup --client codex --check`. The skill is checked in under `.agents/skills/antd`. The CLI's Codex setup supports skill installation. Register its stdio server once in Codex if needed:

```sh
codex mcp add antd -- npx --yes @ant-design/cli@6.7.1 mcp --version 6.7.1
codex mcp get antd
```

On Windows use `codex mcp add antd -- cmd.exe /d /c npx.cmd --yes @ant-design/cli@6.7.1 mcp --version 6.7.1`. The repository's `.mcp.json` supplies the equivalent configuration for clients that read it. Use `antd_info`, `antd_demo` and `antd_token` for the installed version. From `ui/`, check for obsolete properties with `npx --yes @ant-design/cli@6.7.1 lint ./src --only deprecated --format json`.

## Verification

```sh
npx playwright install chromium
npm run licences
npm run gen:types
git diff --exit-code -- src/mapping/generated
npm run typecheck
npm run lint
npm test
npm run test:browser
npm run e2e
npm run build
```

Run `npm run e2e:stack` on Linux or WSL with the quickstart node running and the matching admin token in the environment. Its Vite server uses a temporary working copy of the mapping corpus. The file middleware unit tests exercise POSIX symlinks, permissions and paths. CI runs these tests on Linux. From the repository root, run `python3 ci/change_guard.py --base origin/main` for the committed diff.
