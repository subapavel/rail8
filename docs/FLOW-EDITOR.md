# The flow editor

The flow editor is a screen of the Rail8 UI. It draws a flow file of a package in the working folder and
edits it. The flow file and the editor are two views of one flow. The editor's state is the file's text:
what the editor shows is read from that text, and every edit turns it into a new text. Nothing exists in
the editor that the file cannot hold.

This document is the agreed design. It is built in three stages, and none of them reworks what an
earlier one built:

- **The picture.** A flow opens as a left-to-right diagram, from the calling endpoint through the flow's steps.
  The line fans out at a `to` that picks its endpoint by a prop, to the endpoints it picks among,
  side by side, and at a router with branches, to one column of steps for each branch. A click on a step
  shows its settings, read-only.
- **A straight flow.** Adding, deleting and moving a step, a step's settings in a form, Save. The rules
  of a `route` and the endpoints of a `to` are shown but not edited.
- **The rest.** Editing those and the processes, calling another flow, a new flow from nothing.

A router with branches holds steps of its own, one list for each condition. Every part below holds steps
inside a step; "Steps inside a step" says how such a step is drawn and edited.

## Rules

- The editor lays out the diagram when a flow opens. Resizing or folding its frame changes the view
  for the current tab. The flow file stores only the flow definition. A folded frame is as high as its
  title and description, and its sender and receivers stand centred on it.
- Opening a file never changes it. The file is written only by Save, and only with what `edit` made of
  it.
- An edit changes only what it edits. Every other byte of the file stays as it was: comments, blank
  lines, quoting, the order of keys and steps, one-line `{ … }` steps, line endings. This holds within
  the YAML forms and edits listed under "What `edit` supports"; any other edit is refused, with the
  reason, and nothing changes.
- A step type or a setting the editor does not know is kept, byte for byte, through every edit and save.
- A step's name is optional, and a step is told apart by its `id`, which the editor writes when it makes the
  step and never changes. Without a name the editor shows the step's default (the title of its type; for a
  `process` call, the process) and never writes it.
- A file changed by hand opens as it is, and a file the editor saves reads as a person would have
  written it.
- The UI edits files in the working folder and never the running node. An edited package is deployed as
  any other.

## The parts

Three entry points hold everything. Two of them are pure functions over the text, and they run in the
browser, with one more pure function beside `edit`.

```ts
// 1. The working folder's flow files, through the development server.
interface FlowsApi {
  list(): Promise<FlowList>;
  open(path: string): Promise<FlowFile>;
  save(path: string, text: string, etag: string | null): Promise<FlowFile>;  // null creates the file
}

// 2. What is drawn: the same text and context always give the same view, positions included.
declare function view(text: string, context: FlowContext): FlowView;

// 3. Every change: the new text, or an EditRefused that changes nothing.
declare function edit(text: string, ...ops: Op[]): string;

// Where the value at path stands once the ops are applied, or null when they remove it.
declare function follow(path: Path, ops: readonly Op[]): Path | null;
```

The screen keeps the text of its working copy. Unsaved changes are a text that differs from the one
read. Undo keeps the last 100 texts. The selection is the `path` of the node selected, carried through
every edit by `follow`, so it stays on its step when other steps move; after an undo it is kept while its
path is still in the view.

### The working folder's flow files

The development server serves the flow files of the working folder (`RAIL8_WORKSPACE`) under
`/files/flows`, as it serves the endpoint files. It uses the same rule for who may ask (the UI's own
pages only), the same walk of the folder, the same limits (1,000 files, 16 folders deep, files up to
1 MiB) and the same read-only mode (`RAIL8_READ_ONLY=true` refuses every save). It takes every
`*.yaml` and `*.yml` file whose `kind` is `flow`, as the node reads a package.

| Route | Answer |
| --- | --- |
| `GET /files/flows` | `{configured, editable, truncated, items}`: each file of `kind: flow` as `{path, id}`, or `{path, problem}` when it cannot be read |
| `GET /files/flows?folder=<folder>` | `{flows, packages}`: the flow files under the folder from one walk, each package with its `endpoints`, whether it is `partial`, and its `files` as `{path, text}`; `flows` as each context holds them, once. A list of flows draws their routes from it |
| `GET /files/flows/<path>` | `{path, text, editable, context}` with the file's `ETag`; the context holds `endpoints` and `flows` |
| `PUT /files/flows/<path>` `{text}` with `If-Match` | writes the text and answers as `GET` |
| `PUT /files/flows/<path>` `{text}` with `If-None-Match: *` | creates the file and answers as `GET`, with 201 |
| `PUT /files/endpoints/<path>` `{text}` with `If-None-Match: *` | creates the endpoint file and answers as its `GET`, with 201 |

The refusals:

| Status | When |
| --- | --- |
| 403 | read-only mode, or a request from elsewhere |
| 400 | a path that is no `.yaml` or `.yml` file in the working folder, or both `If-Match` and `If-None-Match` |
| 404 | no such flow file, or, on a create, no such folder |
| 412 | the file changed since it was read, or, on a create, it exists |
| 413 | the text is over 1 MiB |
| 422 | the text is no YAML, or no file of its kind |
| 428 | neither precondition is sent |

A save is written through a temporary file renamed over the old one, one save at a time. A text equal to
the file is not written, so its `ETag` stays the same. The server reads the text it is sent with the same
reader as the browser, and refuses one that is not a flow.

The 412 covers every change made to the file before the save. The server compares the `ETag` once more
just before the rename. A change that another program writes in the moment between that comparison and
the rename is overwritten: no file system call closes that window, as with the endpoint files today.

The context tells the editor what the flow refers to:

```ts
interface FlowContext {
  // the endpoints of the flow's package: the nearest folder above the file that holds package.yaml
  endpoints: { id: string; path: string; scheme: string; direction: 'in' | 'out'; address?: string }[];
  // the flows of the working folder; address is the one their inbound direct endpoint serves
  flows: { path: string; id: string; mode: 'sync' | 'at-least-once' | 'at-most-once'; address?: string }[];
  // the step types the node serves, or why they could not be read
  steps: { type: string; configSchema: unknown }[] | { missing: string };
}
```

The development server answers `endpoints` and `flows`. The browser adds `steps` from the node's
`GET /admin/steps` (below), read through the UI's `/admin` proxy at the same time as the file.

### Reading: `view`

`view` reads the text with the `yaml` library, which gives the place of every node in the text, and
answers what the canvas and the settings panel show:

```ts
interface FlowView {
  readable: boolean;            // false: the file cannot be drawn; the screen shows its text with the problems
  nodes: FlowNode[];
  edges: FlowEdge[];
  problems: { path: Path; message: string }[];
}
type Path = readonly (string | number)[];   // where a value stands in the file: ['steps', 2, 'xpath']

interface FlowNode {
  id: string;           // path as a JSON Pointer, with a suffix for a node drawn beside it: '/steps/2', '/steps/4#calls'
  kind: 'from' | 'step' | 'destination' | 'flow' | 'end' | 'lane' | 'group';
  path: Path;           // what it is drawn for: ['steps', 2], ['steps', 3, 'endpoints', 'domestic'], ['from']
  runsAs: string[];     // at most 8 of the paths its runs have in a message's history, ids joined by '/': 'k3f9x2'; 'm8q1ab/q81mzc'
  runs: number;         // how many paths it runs under, counted without listing them
  type?: string;
  label: string;        // the step's name, else its default name (the process a call calls, else the title of its type)
  defaultName: boolean; // true when label is the default: shown dimmed, never written
  detail?: string;      // 'flows/invoice.xsd', 'partner-domestic · http', 'calls flow order-partner'
  opens?: { flow: string } | { endpoint: string };   // a file of the working folder the node links to
  x: number; y: number; width: number; height: number;   // whole numbers, from the layout only
  parent?: string;      // the lane or frame the node is drawn in
  form?: StepForm;
  locked?: string;      // why edit refuses ops on this node
}

interface FlowEdge {
  id: string; source: string; target: string;
  kind: 'next' | 'choice' | 'join' | 'ends' | 'each' | 'process' | 'calls';
  label?: string;
  insertAt?: Path;      // where a step dropped on this edge is added; the edge into a list's end appends
}
```

The kinds of edge tell apart what a message does:

| Kind | What it means |
| --- | --- |
| `next` | the next step, or the end of the list, for every message |
| `choice` | from a step that chooses to one of its alternatives, taken when the edge's label holds: today from a `to` by prop to one destination |
| `join` | from the end of an alternative to the step after the one that chose |
| `ends` | from a `filter` to the end: the message ends there when its condition fails |
| `each` | from a `split` into the rest of its list, run once per part |
| `process` | from a `process` call to its process's lane, run in place |
| `calls` | from a `to` to another flow, through a `direct` endpoint |

A node's `path` is what it is drawn for: a step, a destination (`['steps', 3, 'endpoints',
'domestic']`), a lane (its list, `['processes', 'enrich', 'steps']`), or `['from']`. Its id is that path
written as a JSON Pointer. A node drawn beside a path takes the path and a suffix in its id:

- `#calls` for the flow a `to` calls;
- `#ends` for a filter's end;
- `#end` for the end of a list;
- `#each` for the frame of a split, on the split's path. A split in a process also frames the rest of
  each list that calls the process, and that frame is on the call's path.

A process's step is drawn once, so ids are unique in a view. A click on a node with a suffix selects the
node of its path, or opens what it links to. A move changes the ids of the steps it shifts, and the
selection follows its step through `follow`. A step's label is its effective name: its `name`, else its
default.

### Writing: `edit`

`edit` takes the operations of JSON Patch (RFC 6902) on paths into the file, and answers the new text:

```ts
type Op =
  | { op: 'add'; path: Path; value: unknown }       // a member is set; at a list index, inserted (index = length appends)
  | { op: 'replace'; path: Path; value: unknown }
  | { op: 'remove'; path: Path }
  | { op: 'move'; from: Path; path: Path };          // steps, also between lists; path counted after the removal;
                                                     // between two keys of one mapping, a rename in place
```

The operations run in order, each on the result of the one before it, and either all of them apply or
none does. They are built only from the paths the current view gives (`path`, `insertAt`, a form's
field), by the functions under "Building the operations". Then `out = edit(text, ...ops)` keeps three promises, and throws `EditRefused` when it
cannot:

1. **It reads back.** `out` reads deep-equal to the file's value with the operations applied, with the
   keys of every mapping in the same order. A new key comes last in its mapping, and a `move` between two
   keys of one mapping keeps the key's place and its comments.
2. **Nothing else changes.** Every byte outside the spans the operations touch is unchanged.
3. **The style stays.** Line endings, indentation and the quoting of untouched values stay as they are.

How the text is changed:

- **A step's span** is its item in the list and the comment lines directly above it, with no blank line
  between. When a blank line stands both above and below the step, the span takes the one below too.
  A move or a delete takes the whole span, so a delete leaves one blank line where there were two.
- **A changed value** is rewritten in place:
  - A scalar keeps its key and the comment after it.
  - A changed mapping is changed key by key, so a new route or destination is one new line.
  - A new key goes after the mapping's last key, or before the `}` of a one-line mapping.
- **A new step** copies the style of the step before it in its list, else the one after it, else block
  style. It is written on one line, `{ … }`, when that step is and the line fits in 100 characters. Its
  keys are written in the value's order. It takes the list's indentation.
- **A moved step** keeps its text, re-indented by one shift when the two lists are indented differently.
- **A new value** is written plain only where both the browser's reader and the node's would read it as
  the same text. Otherwise it is written double-quoted. Numbers and true or false are written as they
  are.
- **Text of several lines** is written as a literal block, `|`, with the indicators its text needs: `|-`
  for no line break at the end, `|+` for more than one, and an indentation indicator when it starts with
  a space. Inside a one-line mapping, or where a block would not read back, it is written double-quoted
  with `\n`.
- **A new file** is `edit('', { op: 'add', path: [], value })`, in block style with two spaces of indent
  (a new flow, or the `direct` out endpoint a call needs).

#### What `edit` supports

`edit` changes these forms of YAML:

- **Block mappings and block lists**, at any indentation that is the same for all siblings.
- **One-line mappings** `{ … }` as a step, or as a value inside a step.
- **Scalars**, written plain, single-quoted or double-quoted. A block scalar (`|`, `>`) is replaced
  whole when its value changes, and is otherwise kept as written.
- **Comments** anywhere. A comment directly above a step is that step's. Any other comment stays where
  it is.

It supports these edits:

- adding, deleting and moving a step in a list of steps;
- setting, adding and removing a step's key, and a key of a mapping or an item of a list inside a step;
- renaming a key of a mapping in place;
- the same on the flow's own keys and on `processes`;
- writing a new file whole.

It refuses an edit whose span holds any of these, with the reason, and changes nothing:

- an anchor, an alias, a tag or a merge key (`<<`);
- a list written on one line (`[ … ]`), a mapping written over several lines in braces, or a complex
  key (`? `);
- a second document in the file.

When `steps`, or the list of steps of a process, is itself in such a form, the flow opens read-only and
says why. Anywhere else, only an edit whose span holds such a form is refused.

#### The flow file's own rules

`edit` writes only what the operations hold: it never writes a step's default name, and it never adds
a key of its own. It refuses any operation that leaves a list of steps empty, a `remove` or a `move`
alike, and removing a process that a step still calls.

#### Building the operations

A few pure functions beside `edit` build the operations from the current view, so screen code writes no
path by hand:

- **Adding a step.** Its value's keys come in this order: `type`, `id`, `name` (only when one is given),
  the step's own settings in the order its form shows them, `retryable`, `recording`. A step of the
  flow's list or of a process's gets a new id that no step of the file has; a step inside a step gets none.
- **Moving and deleting a step.** A `move` or a `remove` of its path.
- **Deleting a receiver** chosen in the picture. The receiver of a send, or of the flow a send calls, goes
  with its send. The receiver of a send by prop is a `remove` of its entry in `endpoints`, and of the
  whole send when it is the last entry.
- **Setting a field.** Emptying an optional field removes its key. A required field keeps its key, and
  empty text is its value, and the check then reports it: a `setProp`'s `set` is a problem while it is empty, since it holds 1 to 256 characters.
- **Renaming a process** (from the stage "the rest"). A `move` of its key within `processes`, which keeps
  its place and comments, and a `replace` of `process` in every call of it. It is refused when the new
  name is no process name or is taken. It warns that the unnamed calls are shown by the new name, while
  the message history keeps the old one on the rows written before.

### Layout

The layout is the editor's own block layout, which keeps the file's order; dagre does not promise to.
It has two kinds of block: a column, blocks one below the other, and a fork, columns side by side that
leave one node and join at the next. A block holds blocks to any depth. Each block is measured (a column
is as wide as its widest block, a fork as wide as its columns and the gaps between them), then placed top
to bottom, centred in its column. Node sizes and gaps are fixed, and positions are whole numbers, so the
same file always gives the same picture.

Open Canvas projects this model from left to right. The flow has a labeled frame that can be resized and
collapsed. Calling and receiving systems have their own frames outside it. Collapsing the flow keeps its
external connections visible. Selecting a step opens its properties below the canvas. Clicking the flow
frame or empty canvas opens the properties of the flow itself. The separator adjusts
the panel height, and the panel controls minimize it, maximize it or restore its previous size.

To prepare a simulation input, mark the connection before the first step as the start and the
connection after the last step as the end. The toolbar's play button opens the preview for a forward
range within one step list. The dialog accepts a body, attachments, properties and headers. The
preview and markers are local to the open editor. Preparing an input does not execute the flow.

- **Lanes.** The flow's `steps` are the main lane. Each process under `processes` is a lane of its own
  to the right, in file order, titled with its name, and drawn once however many steps call it. A
  process that no step calls is drawn too.
- **`from`.** The top node: the inbound endpoint's id and scheme, and the address of a `direct` one.
- **A step** is a node with its label and type, and one setting as its detail, such as a stylesheet.
- **`setProp`.** One node in the line of steps, with the prop it sets and its constant or expression as the
  detail. The flow does not fork at this step: a message goes on to the next step. It only sets a prop,
  which a later `to` reads.
- **`route`, a router with branches.** A node in the line with a fork below it: one column
  for each branch, in the file's order, then the `otherwise`. The branches are the picture's "branches";
  the file calls them ways.
  - Each column is entered by a `choice` edge labelled with the branch's name, else its condition with
    runs of space made one and cut to 100 characters, as the message history names it; a branch with
    neither yet is "Branch" and its number, and the `otherwise` is "Otherwise".
  - The columns meet at a join point before the step after the router. A router that is last in its list
    has none: its columns go on where that list goes on, to the end of the flow or back to the call of a
    process, and a final `to` connects to its receiver as it does without a router.
  - An empty branch is a straight line through a point, as long as the fork, with an insert point.
  - The label and the buttons of a branch stand at the start of its own line. A problem marks the
    innermost step that holds it, so the router does not carry the marks of the steps in its branches.
- **`to` with `endpoint`.** One node with the endpoint and its scheme.
- **`to` with `byProp`.** Today the only fork: a column of one destination node per entry of
  `endpoints`, side by side in the file's order, each reached by a `choice` edge:
  - The edge is labelled with the prop's value.
  - It also carries a condition, but only where the file makes it certain. Walking back from the `to`
    in its own list, the nearest `setProp` of that prop with `set` is the one that decides. No step between
    them may be a `process` call or a step of a module or plugin, since each of those may set a prop. Then
    only the entry for that value is taken and the others are marked "never taken"; a value no entry covers
    is a destination with a problem. When the `setProp` has `value`, the expression is shown once above the
    fork and the edges carry no condition. The same labels stand when a router with branches comes right
    before the send and each of its branches is one `setProp` of that prop with `set`.
  - A `to` with `byProp` whose prop no `setProp` of the file sets gets a notice, "no step of this flow sets
    PARTNER: a setProp before the send sets it". It never blocks a save or a deploy, since a custom step or
    an adapter may set the prop.
  - While every `setProp` of the prop has `set`, an entry of `endpoints` whose value none of them sets gets
    a notice at its key, "no step of this flow sets PARTNER to north". When one has `value`, the body
    decides the value, and no entry gets the notice.
  - "Add a row" starts the new entry from a value a `setProp` gives the prop that no entry covers yet, else
    from `value`. When every `setProp` of the prop has `value`, no value is offered, and a line under the
    table says the values are typed.
  - Every destination joins the step after the `to`, as the flow goes on with the reply.
- **A call of another flow.** A `to` whose endpoint has the scheme `direct` and an address that a flow
  of the working folder serves has a `calls` edge to a `flow` node beside it. That node shows the flow
  called and whether the caller waits for its reply (a `sync` flow) or hands the message over. It opens
  that flow. A `direct` endpoint whose address no flow serves is marked as a problem.
- **A flow of schemaVersion 2.** `from` names its sender by adapter, and by the connection it fetches
  from, or the address a `direct` one serves. A `to` names an adapter and a connection, each chosen by
  name: the adapters the node serves in that direction, the connections of that adapter. A call of
  another flow is a `to` with the adapter `direct` and the address in its `settings`; adding one writes
  that step and creates no endpoint file. The sender's schedule has a field for its period (`every`),
  hidden while the node says the adapter does not receive in rounds and the flow sets no schedule, and
  for a schedule written by its times (`at`, `zone`), which is kept as the file holds it. A
  problem marks an adapter the node does not have or that does not connect that way, and a connection
  of another adapter, once the node and the environment's connections could be read. The sender's and
  each `to`'s `settings` are the fields of the adapter's flow form for that direction, as the node
  describes it, in the UI's language: a field shown only for some value of another is hidden until it
  has one, and the fields and the form's rules are judged as the node judges them. The keys no field
  describes stay in a raw editor of their own, each marked as a problem. While the node's description
  is not known, or the adapter's flow form describes nothing, the settings are one raw editor. The UI
  calls the platform's adapters `direct`, `http` and `sftp` by titles of its own ("Direct call",
  "HTTP", "SFTP"), and any other adapter by its scheme.
- **The adapter on the line.** In a flow of schemaVersion 2 the sender's adapter is the line from the
  sender's box to the flow, and each `to`'s adapter is the line from that step to its receiver's box.
  A `to` with neither a connection nor an address still has a box, named by its adapter or "no
  receiver". The line carries the adapter's name as a button, which the keyboard reaches with Tab;
  choosing it, or the box at its end, opens the line's properties: General (the adapter, the
  connection, the settings no tab of the adapter's form holds, and the keys no field describes), then
  each other tab of the adapter's form. A problem in those settings marks the line, not the step. The
  step keeps General, On error and Processing; the flow's own settings keep the rest of the flow. A step added as
  a `to` opens its line, as the adapter is chosen first. The file keeps its form: the line is drawn from
  the keys the sender and the `to` already hold, and it has no name of its own.
- **A send that waits, and one that hands over.** A send waits for its receiver and goes on with the
  reply where the adapter gives one; a dashed line runs back beside its line, into the step. A call of
  a flow whose delivery mode is not `sync` hands the message over and goes on at once: its line has no
  way back, and its tile shows the asynchronous send instead of the synchronous one. The line's tooltip
  says which. This holds in schemaVersion 1 as well, on the line to the
  receiver's box.
- **`filter`.** A node with a `next` edge down and an `ends` edge to an end node beside it.
- **`split`.** An `each` edge into a frame around the rest of its list, titled "each part of <xpath>".
  A split inside a process also frames the rest of each list that calls that process.
- **`process` call.** A node with a dashed `process` edge to its process's lane. A step in a lane lists
  in `runsAs` up to 8 of the paths it runs under, one per call (`m8q1ab/q81mzc`), and in `runs` how many
  there are. Calls are counted to 8 levels, the deepest the node allows; a loop is not followed.
- **The end of a list.** The flow's own list ends the run. A process returns to its caller. When the
  flow finishes by sending to a receiver, the last connection goes directly to that receiver and
  offers the append action. Other lists show their end explicitly.
- **A step of a type the node does not serve** is drawn as a step with a warning, in its place.

At most 2,048 nodes are drawn. A larger flow opens with a diagnostic explaining the limit.

### Settings

Every form is drawn from a settings description, as an endpoint's is, by the same controls and with the
same raw JSON editor for what is not described:

```ts
interface StepForm {
  path: Path;                       // the step's place in the file
  settings: StepSettings;
  values: Record<string, unknown>;
}

// A settings description as GET /admin/components serves one, whose fields may also be lists and maps.
interface StepSettings extends Omit<SettingsDescription, 'fields'> {
  fields: StepField[];
}
type StepField =
  | (SettingsField & { emptyAllowed?: boolean })                          // text, secret, integer, boolean, choice
  | (Omit<SettingsField, 'type'> & { type: 'list'; item: StepField[] })   // ordered rows, each of these fields
  | (Omit<SettingsField, 'type'> & { type: 'map'; key: { pattern?: string }; value: StepField });
```

An endpoint's description knows five types of field. A step's needs two more: a `route`'s `routes` is an
ordered list of rules, and a `to`'s `endpoints` maps a value to an endpoint. The node's settings
description stays as it is; these two types are the UI's own, for step forms only:

- **`list`.** Ordered rows, each of the fields in `item`, shown as a table. A row can be added, removed
  and moved.
- **`map`.** Rows of a key and its value, in the file's order, shown as a table. Each key is unique and
  matches `pattern`.

A step needs at least one row of each such table: the only row's Remove is disabled and says so.

A text field marked `emptyAllowed` takes empty text as a value, and the check accepts it there. A `setProp`'s `set` is not such a field: the node refuses it empty.

Both are shown read-only until the stage "the rest", which edits them. A row's change is an `add`,
`replace`, `remove` or `move` on its path, as any other field's.

The description of a step comes from one of these sources:

1. **Built-in steps** (`to`, `route`, `setProp`, `filter`, `extractKey`, `validate`, `split`, `process`).
   - They are described in the UI, with the `language` of their expressions where the node takes one
     (`route`, `setProp`, `filter`, `extractKey`, `validate`, `split`).
   - The choices of `to`'s `endpoint` and of `process`'s `process` are filled from the context and the
     file.
   - A test checks these descriptions against the flow schema and the node's rules: the keys each type
     requires, the keys it takes (a `process` call takes only `type`, `name` and `process`), and each
     field's type and pattern.
2. **Steps of modules and plugins** (`xslt`, `xsd`, `jq`, `mapping` and a plugin's types).
   - Their `configSchema`, from `GET /admin/steps`, describes the keys the node checks against it: all
     of them but `type`, `name`, `retryable` and `recording`. It becomes fields:
     - a string becomes text with its pattern, and a string with an `enum` a choice;
     - an integer becomes a whole number with its bounds, and a boolean a switch.

     `description`, `default` and `required` carry over.
   - Any other property becomes a raw field.
   - A schema without top-level properties is not described, and the form is one raw JSON editor.
   - When the node later serves a step's own settings description, the form takes that instead, with no
     change to the flow file.
3. **A step of a type the node does not serve**, or every non-built-in step while `/admin/steps` cannot
   be read, gets the raw editor and says why. It can still be moved and deleted.

Every step also has the tab "Step":

- `name`, with its default name as the placeholder. An empty name removes the key. A rename loses
  nothing: a row of the message history keeps the name its step had when the row was written.
- `retryable`, `recording.level` and `recording.payload`, for every type but `process`, which takes
  none of them.

A key no field describes keeps its own raw field and its own lines.

A `to` whose adapter offers retry conditions also has the tab "On error", with its `retryOn`:

- The conditions its adapter offers (`GET /admin/components`) are chips, labelled in the UI's language
  and never by their internal names, in the adapter's order; a chosen condition that takes codes, such
  as `status`, has a field for them. No chip chosen writes `retryOn: []`, which retries no such fault.
- A send gets its adapter's default list as it first gets an adapter or an endpoint, in the editor and
  in the New flow dialog. Choosing another keeps a list the new one's adapter takes, writes that
  adapter's defaults over one it refuses, and removes the list when that adapter offers none.
- A send without `retryOn`, as one written before the list, shows "Earlier rules", with an action that
  writes its adapter's defaults.
- The list is judged as the node judges it. One the chips cannot show (not a list, an entry the adapter
  does not offer or names twice, codes on a condition that takes none) stays in the raw editor of the
  step's own keys, with its problems; so does every list while the node does not tell the conditions of
  each adapter the send may use. With a send by prop, the chips are the conditions every one of its
  adapters offers, and a send by prop with one adapter that offers none has no tab.
- The step's tile sums the list up in its tooltip: the conditions it retries on, that it retries no
  fault, or that it retries by the earlier rules.

Every field the UI describes has a label among the UI's texts, in every language: the built-in steps', the "Step"
tab's, the flow's own settings' and the settings of the platform's own modules' steps. The form shows a field by its label,
and a problem names its place by it ("Step validate, Schema"), or by the group its key is in ("Flow, Delivery"). A field
of a plugin's step is labelled by its property's `title` in the `configSchema`, else by its key. A test fails for a
field that has no label.

**Endpoints** are shown through their component's settings description, as in the endpoint form. A
click on `from` or on a `to`'s endpoint or destination shows the endpoint file's form read-only in the
panel, with "Open endpoint", which opens its own tab, where it is edited.

**The flow's own settings**, which no node of the picture stands for (`id`, `version`, `description`,
`delivery`, `recording`, `limits`, `partitionBy`, `forwardHeaders`, `retry`), are in the panel while
nothing is selected, and below the endpoint's form for `from`. They are read-only until the stage
"the rest", where a new flow needs them.

**Problems** are found after every edit, in the whole flow and not only in the step edited, and marked
at once on the canvas and in the form. An edit can break a rule far from the step it changes: a step
moved into a process may call that process. `view` finds the problems of every rule an edit in the
editor can break, as it meets them while it draws:

- **Names.** A name is at most 100 characters long, has no space at either end and no control or format
  character. Two steps of a flow may share a name: each is marked with a warning, never a refusal.
- **Ids.** Every step has an `id` of the form the node takes, and no two steps or ways of the file share
  one; a step without an id is a problem, and Edit gives it one.
- **References.** A step names an endpoint of the package and a process of the flow. A `direct`
  endpoint's address is one that a flow serves.
- **Processes.** No process calls itself, and calls and branches nest at most 8 deep.
- **Branches.** A router holds 1 to 64 branches, each a mapping with its `id`, its `when` (the
  `otherwise` has none) and its `steps`; a `set` in a branch and `retryable` on a router are problems. A
  `route` with `prop`, the form of earlier versions, is a problem too: the step is marked with the node's sentence
  and deleting it is offered. Nothing is converted.
- **Set prop.** A `setProp` step takes `prop` and exactly one of `set` and `value`; `language` and `default`
  go only with `value`. Its form offers the prop, then a choice between a constant and an expression with its
  language and default. The help says that the default answers "nothing selected or empty", never "several".
- **Keys.** A built-in type's required keys are there. A key no field describes is a problem only where
  the type closes its keys: a `process` call takes no key but `type`, `name` and `process`, and a step
  of a module or plugin no key that its `configSchema` closes out with `additionalProperties: false`.
- **Settings.** Each step's settings are checked against its description, as the endpoint form checks
  an endpoint's, apart from the rule on undescribed keys above.

The rules of names and processes repeat the node's own. One file of cases, each a flow and the problems
it must give, is run by the node's test and by `view`'s test, so the two cannot drift apart silently, as
the endpoint form's checks share their cases with the node today. The built-in types' keys are checked
against the flow schema.

The flow's own settings cannot be edited before the stage "the rest", whose form checks them in the same
way. The browser repeats no other rule of the node: the 1,024 steps of an expanded flow and the rules of
`delivery`, `limits` and `retry` are left to `rail8 validate` and the deploy.

Check lists every problem in one place. Save stays possible with problems, as in the endpoint form,
since a file may have them when it opens: Save is refused only while a field holds text it cannot turn
into a value. `rail8 validate` and the deploy stay the authority.

### Files the editor cannot fully understand

- **No YAML, not a mapping, not a flow, or a `steps` that is no list.** The file is listed with its
  problem. Its tab explains why the diagram cannot be opened.
- **A `schemaVersion` other than 1 or 2.** The file is drawn when it can be, and opens read-only, saying why.
- **A step that is no mapping with a text `type`.** It is drawn in its place as a step with a problem,
  locked.
- **Anchors, aliases, tags, merge keys or a second document.** Operations on the spans that hold them
  are refused, with the reason on the node. An edit elsewhere still works.
- **A plain value the node would read differently from the browser.** The node reads YAML with Jackson,
  by YAML 1.1 rules, but keeps `yes`, `no`, `on`, `off`, `y` and `n` as text. `0o17` and `1_000` are
  examples. Such a value is a problem, and its key is locked.
- **A key used twice in one mapping.** A problem; that mapping is locked.
- **Unknown keys, unknown step types and unknown top-level keys.** They are shown raw and kept byte for
  byte.
- **A missing or repeated id, a missing process or endpoint, or a call of a process that loops.** The flow is
  drawn, with the problems marked. Duplicate names are marked with a warning.
- **A working folder only partly read.** When the walk was cut short, or a file of the package could
  not be read, a reference that is not found is a warning ("not found in the working folder"), not a
  problem.
- **A `direct` address that two flows serve, or that an environment's overlay changes.** It links to no
  flow, and says why. The picture draws an endpoint's own `config`; its form shows the overlays, as in
  the endpoint form.

Only what `edit` cannot splice locks a part of the file: the forms under "What `edit` supports", a plain
value the two readers read differently, and a key used twice. Every other finding is a problem shown
on the flow, which leaves editing open.

## Steps inside a step

A router with branches, a `route`, holds a list of steps for each of its branches and for its
`otherwise`. The editor is built so that steps inside a step need little of their own:

- **Lists of steps are found, not named.** `view` and `edit` know a list of steps by its path:
  `['steps']`, `['processes', 'enrich', 'steps']`, `['steps', 3, 'routes', 0, 'steps']`,
  `['steps', 3, 'otherwise', 'steps']`. Which keys of a step hold lists of steps is part of the built-in
  step's description in the UI (`stepLists`, patterns such as `['routes', '*', 'steps']`); only a `route`
  has them. `view` walks every list it finds, to any depth within the limits. What holds for
  a list holds for a nested one: a step's span and its comments, new and moved steps, default names and
  unique ids. A list is never left empty, with one exception: a branch's steps may be `[]`, a branch that
  goes straight on to the step after the router.
- **Ids and the selection.** A node's id is its path, so a nested step's id is its path too, such as
  `/steps/3/routes/0/steps/1`. When two branches swap, `follow` carries the selection to the step's new
  path, so it stays on the step and not on the place. A branch has an id of its own, of a step id's form,
  and no two steps or branches of the file share one.
  - A new step or branch gets a fresh id. A copy of a step or of a branch gets fresh ids for itself, for its
    branches and for every step inside.
  - A branch without an id, or whose id another step or branch has, is a problem, and Edit gives it a new
    id as it does a step, the later of two in the file.
- **Drawing.** As "Layout" says for `route`: a fork below the router, one column for each
  branch, each entered by a `choice` edge, all joining the step after it. This is the fork a `to` by prop
  draws, with a column of steps where a destination stands.
- **Editing.** The properties of a router show its branches in a table, and the `otherwise` as its last row.
  - While the flow is edited, a branch's name and condition change in place; a branch is added at the end,
    moved up or down, copied (with fresh ids) and removed. The `otherwise` is added when the router has
    none, and removed.
  - Removing a branch or the `otherwise` that holds steps asks first and counts the steps that go with it.
    The last branch with a condition is not removed: the table says why, and the router is removed
    instead. A router holds at most 64 branches.
  - A router from the palette comes with one branch whose condition is still to be written, which is a
    problem until it is, and an `otherwise`, each with no steps.
  - A step goes into an empty branch from its insert point in the picture. The steps inside are added,
    moved and deleted on the canvas as in any list, and moved between a branch and the line around it,
    or another branch, which a `move` between lists does; the step keeps its id. A step cannot be moved
    into one of its own branches. A step or a router is copied right after itself.
  - A receiver chosen in the picture goes with its send, as it does outside a branch.
  - Every change edits the file's text in place, so its comments and layout stay, and Undo takes it back.
- **What the editor does not do.** It does not move a branch to another router.

The tests of `view` and `edit` give a made-up branching type a `stepLists`, draw it, and add, move and delete
steps inside it; the router's own tests do the same for the router.

## The node: `GET /admin/steps`

The admin API gains one route. It lists the step types of the node's modules and plugins, sorted by type:
`{"items": [{"type": "jq", "configSchema": {…}}]}`. The built-in steps have no factory and are not
listed. It is behind the same browser rule and token as every other `/admin` route. Nothing in
`rail8-api` changes: `StepFactory.configSchema()` exists today.

## Where it lives

- **The screen.** The flow's tab sits with the endpoint form in the UI, and both edit files of the
  working folder, each opening from its package's tab or from Quick open. A flow's tab is the canvas (React Flow, with Ant Design tokens, as the mapping
  studio's) with a drawer for the settings. It opens read-only: Edit, then Cancel, Check and Save, as
  the endpoint form does. Save sends the text with `If-Match`; a refusal with 412 opens the dialog that
  says the file changed on disk. Closing a tab with unsaved changes asks first. The canvas's keys
  (Delete, the arrows, undo) act only while the canvas has the focus, never while a field of the form
  has it.
- **The development server.** It shares one helper for the working folder with the endpoint files: the
  walk, finding a path inside the folder, the `ETag` and the write through a temporary file.
- **The code.**
  - `view`, `edit`, `follow` and the functions that build operations are pure TypeScript, with no
    browser or Node API. The development server imports the reader from them.
  - `yaml` (2.x, ISC licence, no dependencies of its own) joins the UI's dependencies.
  - `js-yaml` stays where it is used today.

## Tests

- **`edit`, on golden pairs of texts.**
  - Before, operations, after, for every flow under `examples/`.
  - Files written to be awkward: comments in every place, one-line steps, CRLF, anchors, unknown keys
    and types, processes.
- **A property test.** Random series of operations on those files, checking that:
  - every byte outside the touched spans stays;
  - the text reads back as the patched value, keys in order;
  - `view` of the result draws what the operations say;
  - a path carried by `follow` holds the same step after the operations.
- **`view`.** A golden view per file, positions included, which also shows that the same text gives the
  same picture.
- **Steps inside a step.** A made-up branching type, drawn and edited, as "Steps inside a step" says.
- **Problems.** For each awkward file, the problems it must give, each with its path. The shared file
  of cases for the rules of names and processes, run by the node's test and by `view`'s.
- **The development server.** Tested on a temporary folder, as the endpoint files' server is.
- **The screen.** Tested against a fake `FlowsApi` that keeps texts in memory with a counter as
  `ETag`, and answers 412 and 403 as the server does.
- **The node's route.** Tested with the admin API's tests.

## Limits

| What | Limit |
| --- | --- |
| A flow file | 1 MiB |
| Files listed | 1,000 |
| Nodes drawn | 2,048 |
| Rules shown on a route's node | none: a route has no rules, its branches are drawn as columns |
| A branch's condition as the label of its edge | 100 characters |
| Branches of a router | 64 |
| Names listed in a node's `runsAs` | 8 |
| Levels of process calls and branches counted | 8 |
| A path | 68 steps deep: 32, and 4 more for each of up to 9 levels of router branches |
| Operations in one `edit` | 256 |
| Undo | 100 texts |

## What each stage builds

1. **The picture.**
   - The routes `GET /files/flows` and `GET /files/flows/<path>`, and the context.
   - `GET /admin/steps` on the node.
   - `view`, walking every list of steps by its path, with every node kind, lane and fork above.
   - The problems `view` finds in the whole flow, and the file of cases it shares with the node.
   - The canvas, and the settings panel read-only, endpoints and the flow's own settings included.
2. **A straight flow.**
   - `edit` and `follow` for adding, deleting and moving a step in a list, and for the keys of a step,
     with the functions that build those operations.
   - Edit, Check and Save, and `PUT` with `If-Match`.
   - The forms' fields editable, except `list` and `map` fields.
3. **The rest.**
   - `list` and `map` fields editable: the routes of a `route` and the `endpoints` of a `to`.
   - Processes in their lanes: adding, renaming and deleting a process, and moving steps between lanes.
   - A call of another flow: a `to` a `direct` out endpoint whose address the flow called serves.
     - When no such endpoint file exists, it is created first, as a save of its own: the endpoint files'
       route gains `PUT` with `If-None-Match: *`, taking `{text}` that `edit('', …)` writes.
     - Then the flow is saved.
     - Cancel leaves a created endpoint file in place: it is listed, and unused.
   - A new flow from nothing.
   - The flow's own settings editable.
