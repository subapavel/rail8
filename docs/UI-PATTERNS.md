# UI patterns

How a screen of the Rail8 UI (`ui/`) looks and behaves. The frame and the pages follow Ant Design Pro: its demo pages
[Advanced Profile](https://preview.pro.ant.design/profile/advanced) and
[Search Table](https://preview.pro.ant.design/list/table-list) are the reference, and the pictures in `docs/ui/frame/`
show both side by side. Every component is antd 6 or ProComponents v3, every size and colour a design token, in the
default size and in both themes.

## What a screen shows

A screen shows objects, their names and how they relate, as a person thinks of them: a party with its systems, a
system with its connections, a flow that uses a connection. It never shows how they are stored: no composed key, no
path, no kind of file and no layout of folders, not as a column, not in a detail, not even small. Where a person seems
to need an internal identifier, to copy it or to search by it, the screen leaves it out and the case goes to the owner.
What a person wants to do in the UI is not refused because of how the thing is stored.

A field that refers to another object, such as the endpoint a new flow arrives at, is a `Select` of those objects by
name, searchable; nothing that names one is typed. When there is none to choose, the field is disabled and its help says
what to create first.

## The frame

`ui/src/Shell.tsx` draws the frame with ProLayout; screens never draw it.

- **Side menu**, 232 px wide, the full height of the window and fixed: a white surface parted from the page by a line.
  Its head, as high as the header and the row of tabs together, so that its line continues the line under the tabs,
  holds the brand's large logo. Under it the screens of the registry in their
  groups (Overview, Monitor, Design), each with its icon; the shown screen's item is marked in the primary colour on a
  light blue. The header's toggle, or Ctrl+B or ⌘B, collapses it to the icons, each with its name as a tooltip: the
  mark alone in the head, the mark and the larger icons on the middle of the column, the shown screen's item a square,
  and the groups, without their titles, parted by lines with air around them. Below 1280 px wide it collapses by
  itself; from 1280 px the frame keeps its shape.
- **Header**, 60 px high, beside the side menu: a white surface parted from the page by a line. At its left the menu's
  toggle and the shown tab's breadcrumb: the screen's group, the screens it was opened from, each a link back, and its
  own title. At its right Quick open with its key (Ctrl+K or ⌘K), the language switch, the theme switch and the user.
  Quick open finds a screen, an open tab, and, once something is typed, an artifact of the working folder by its name
  or its package's name: a flow, an endpoint, a mapping or a test, each shown with its kind and package and opening in
  its tab under the breadcrumb it has when it is opened from its package.
- **Workspace tabs**, in a row of their own under the header: one tab per open screen, with its menu (close, close
  others, close to the left or right, close all but pinned, pin), the list of hidden tabs, the unsaved-changes question
  and the keyboard.
- **Content**, the rest: the shown tab's page on the light grey page background, at most 1600 px wide and centred.

A module adds screens through its `module.tsx` and opens tabs with the `open` its screen's `render` gets; the frame does
the rest. The menu lists the screens of whole lists, such as Packages, never one per kind of artifact: an artifact's
editor opens from its package's tab or from Quick open, its breadcrumb starts from Packages and its package, and the
menu marks Packages while it is shown.

## A page

Every screen but a canvas renders inside `Page` (`ui/src/Page.tsx`), which is ProComponents' PageContainer with the
title as the page's heading of level 1: 24 px, semibold. A canvas draws its own frame. A page whose heading names what
it read, such as a flow's title, puts `TabBreadcrumb last={…}`, from the same file, to end the header's breadcrumb with
that name in place of the tab's title. The frame gives a page the **gutter**: `paddingLG` (24 px) at the sides, above
the header block and below the body.

A page uses PageContainer's own slots and nothing beside them:

| Slot | Holds |
| --- | --- |
| `title` | the screen's or the object's name |
| `tags` | a short state of the whole page, such as a version and one state tag |
| `extra` | the page's actions: a More menu first, the others as text buttons, the one that applies now last and primary |
| `content` | a detail page's description on one line; nothing on a list page |
| `extraContent` | the object's key state, at the right |
| `tabList` | the page's own tabs, each with its count when it lists things |
| children | the sections, one titled card each |

A page shows no explaining text, beyond the one sentence of an empty list: what a screen is for and how the platform
works is the documentation's. Every button of a page carries its action's icon and its text (see Actions and their
icons). Only where its row or bar has no room for the text is it its icon alone (`Button` with `icon` and no text),
inside a `Tooltip` that names it, with that name as its `aria-label`.

## A list page

Reference: Pro's Search Table; in Rail8, Packages (`packages-*.png`, `packages-search-*.png`), and Messages
(`messages-*.png`) for a list with a search form.

- `Page` with the title, which holds the count of the rows the list shows once it is read, such as "Packages (2)",
  the page's actions in `extra` (Refresh first, as a button with its icon and its text, the main one last and primary), and no `content`.
  The page's title is its one heading: the card has no `headerTitle`.
- One card per list: a ProTable with `search={false}`, `options={false}`, and `toolbar.search` at the card's top
  left, an `Input.Search` with `allowClear` and an `aria-label`, which narrows the rows as it is typed over the texts
  the rows show, such as a name and a description. A column of few values that people pick rows by gets `filters`; a column it
  makes sense to order by, such as a name or a date, gets a `sorter`. A list filtered by many fields uses a search form
  instead, as Messages does.
- Plain columns: one fact per column, one line where it fits. The details of an object belong on its own page.
- The name column is a link (`Button type="link"` with the class `rail8-link`) that opens the object's tab.
- The status column is the status vocabulary below; a kind column shows its kind's icon with its word; a user is their
  name with the avatar of their initials (`UserName`).
- The actions column is `RowActions` (see Actions and their icons).
- A text column that tells objects apart, such as a description, takes the width the other columns leave and is cut
  to one line (`Typography.Text` with `ellipsis`), whole on hover; every other column is as wide as its content, on
  one line. The table's class `rail8-one-line` and that column's class `rail8-fill` do this.
- A list with no rows says so in the table with `EmptyList` (`ui/src/EmptyList.tsx`): a small picture, what is
  missing, one sentence of what belongs there, and the actions that make the first row, such as New package, when the
  caller may take them, though the page's corner holds them too. A search that matches no row says so in a few words
  (`Empty` with `Empty.PRESENTED_IMAGE_SIMPLE`), with the text searched for.
- A second list of the same page is a second card below.

## A detail page

Reference: Pro's Advanced Profile; in Rail8, a package's tab (`package-*.png`).

- `Page` with the object's title (its name where it has none) as `title`, its version and one state tag in `tags`, the
  tag's hint as its tooltip.
- The description in `content`, one secondary line that ends in an ellipsis and shows the whole in a tooltip.
- A few actions in `extra`: the rare ones as icon and text items of one More `Dropdown`, first; the others as text
  buttons; the one that applies now last and primary. A disabled action says why in a tooltip, a disabled menu item
  under its name.
- An action that needs doing, such as a failed deploy or nodes behind the pool, is one `Alert` under the head, on every
  tab.
- The object's views in `tabList`, Overview first: one titled card of label–value rows,
  `Descriptions colon={false}`, one column, two from `lg`. The page opens on the view that needs the user now, else on
  the main list. A view stays mounted once shown, so it keeps its open rows and the pages it read.
- A card of a kind of object that can be created has one Add `Dropdown` button, first in its row above the list, its
  items built from one list of the kinds with each kind's icon and New text; it shows on a server that takes writes
  even while the card is empty.
- Below, the shown view's sections, each a titled card. Two cards stand side by side from the `xl` breakpoint on
  (`Row` with the `marginLG` gutter, `Col xs={24} xl={12}`).
- Objects that live in folders, such as a package's artifacts, are one tree in one card: a `Table` with tree data,
  folders first, each row with its kind's icon and word. Above it, a `Segmented` filter by kind with each kind's count,
  a search box that finds by the name of an artifact or a folder, and Expand all and Collapse all as icon buttons with
  tooltips. Choosing a folder's name (a text `Button` with `aria-pressed`) chooses it for the Add menu, beside which a
  closable `Tag` names the chosen folder; the chosen row has the primary background token.
- A route, such as a flow's in its row of the tree or the steps a message ran among its facts, is `RoutePicture`: one
  line of names that wraps where it must, an arrow between each two, where messages come from and where they go as
  tags, a failed step in the danger colour with the word failed. It shows names only, and at most six steps.

## A canvas page

Reference: none in Pro; in Rail8, the mapping studio (`canvas-*.png`).

The flow editor and the mapping studio render without `Page` and fill the content area, with no gutter: the canvas
needs every pixel. Their toolbar and panes are their own.

## Sections and cards

- A section is a ProCard (or Card) with `title` as a heading of level 2, `headerBordered`, and its one action or note in
  `extra`.
- A card holds one table, one description list or one form.
- Cards stack with `Flex vertical gap="large"`.
- Headings take the font of the card's title: `workspace.css` resets their margin and size.
- A card on a page has 10 px corners and is raised off the page by a soft shadow.

## Forms

- A field's help text stands behind a question mark icon beside its label: `helpTip` of `ui/src/HelpTip.tsx` as the
  `Form.Item`'s `tooltip`. Tab reaches the icon, its text shows on hover and on focus, and a screen reader hears it as
  "About" the field's label. A heading's help, such as a card's, is `HelpIcon` after it, in the same way.
- Under a field shows only what is wrong with it, in words.
- A closed set is chosen, never typed: see below.
- A dialog has no sentence of what it does above its fields. A warning before an action that cannot be undone stays
  in the dialog, in words.

### A closed set is chosen

A setting whose values are a known, closed set offers those values, and a value outside them cannot be entered through
the field at all. A text field is for a value only the author knows: a name, an expression, an address, a number.

- **A set fixed by the platform**, such as a delivery mode: a `Segmented` of up to three options, "Not set" counted
  among them, else a `Select`.
- **A long set**: a `Select` with `showSearch`, searched by the labels its options show, from eight options on.
- **A set the installation answers**, such as the expression languages, the adapters or the connections of the
  environment: the values come from the node's admin API, so that what a module or plugin brings is offered too; the
  UI's code holds no list of them. It is a searchable `Select` however few they are now, since the set grows. While the
  node is asked, the select shows it is loading. When the node cannot be asked, or has none, the select is disabled and
  its help says why, and what to add first. When the admin API does not tell the set, the screen waits for a route that
  does, and the case goes to the owner.
- **A set the flow being edited holds**, such as the keys its steps extract or the props and values its Set prop steps
  set: the values are read out of the flow in front of the person, so nothing is loaded and nothing is asked. While the
  platform reads the value from that set only, as the ordering key, which a step of the flow must extract, it is a
  searchable `Select`, disabled while the set is empty, with help that names the step to add. A value of the set that
  the platform still refuses, as a key extracted inside a branch, is listed but cannot be chosen, and its note under
  its name says why; the rules the editor cannot read from the flow are left to the platform's check. While the value may also
  come from where the editor cannot see, as a prop an adapter sets when the message arrives or a module's step sets, it
  is an `AutoComplete`: opened it lists the flow's values, then those that hold what is typed, and any other typed value
  is taken. While the set is empty and the field holds no value, its help says what to add, or that a value may be
  typed; a value it holds is judged by its warning alone, so the field never says one thing twice.
- **The default is marked**: an empty optional field reads "Not set (default: …)", and the default's option carries
  the note Default under its name.
- **A problem** is written to follow the place it names, in a list after its place and under its field after the
  field's label: from a small letter, with no full stop, as "no step of this flow extracts the key invoiceId". A help
  line that says why a set is empty stands alone and is a whole sentence.
- **A value the file holds that the set lacks** stays shown as it is, with a warning that names it, and a `Select`
  offers no way to type another; the platform's check refuses it as before. The field shows the warning as a warning,
  never as an error. A value of an `AutoComplete` is warned of only when the flow tells all the values it may take: a
  send's value that no Set prop step sets its prop to, while each of them sets a constant.

## Tables

- `size="small"`; the header is sunken, no line parts the columns, digits are of equal width, and a row shows its
  sunken hover background.
- The table takes the card's whole width. The column that tells rows apart most, such as a description or the users of
  a secret, takes what the others leave and wraps; a column of short content (a kind, a state, a date with its user,
  the actions) keeps to one line (class `rail8-nowrap`) or gets a `width`. No column is so narrow that a date or a word
  breaks.
- Numbers align right.
- An empty cell shows `-`.
- An id or a commit is `Typography.Text code`.
- The details of a row open in the row itself (`expandable`).
- A list that can grow past one screen pages or virtualises, and says when it stops early.

## Empty, loading, failed

The content area always shows one of these.

| State | What shows |
| --- | --- |
| Loading | `ReadSpinner` with what is read, such as "Reading the packages", in place of the content |
| Empty | a list with no rows: `EmptyList`, as a list page has it; else `Empty` saying what is missing, and an action the page does not already show, if there is one; in place of a whole page's content it starts with a heading of level 2 |
| Failed | `Alert type="error" showIcon`: "The … could not be read", the reason, and Try again as its action |
| Partly read | `Alert type="warning" showIcon` above the content, saying what is missing |

## Actions and their icons

Every action shows its icon, and one action has the same icon on every screen, in a row, on a page and in a menu.
`ActionIcon` in `ui/src/rows.tsx` holds them; an action with no icon there gets one there first.

| Action | Icon |
| --- | --- |
| Refresh | `ReloadOutlined` |
| New, Create | `PlusOutlined` |
| New folder | `FolderAddOutlined` |
| Edit, Overwrite, Change | `EditOutlined` |
| Delete | `DeleteOutlined` |
| More actions | `EllipsisOutlined` |
| Roles | `SafetyOutlined` |
| Block | `StopOutlined` |
| Unblock | `UnlockOutlined` |
| Reset password | `LockOutlined` |
| New token | `KeyOutlined` |
| Revoke | `DisconnectOutlined` |
| End sessions | `LogoutOutlined` |
| Deploy | `RocketOutlined` |
| Commit | `CheckOutlined` |
| Discard changes | `RollbackOutlined` |
| Fetch | `CloudSyncOutlined` |
| Pull | `DownloadOutlined` |
| Push | `UploadOutlined` |
| Get a package | `CloudDownloadOutlined` |
| Lock the dependencies | `PushpinOutlined` |
| Expand all, Collapse all | `PlusSquareOutlined`, `MinusSquareOutlined` |
| Older | `HistoryOutlined` |
| Open, Show in its tab | `ExportOutlined` |
| Where used | `NodeIndexOutlined` |
| Restart | `RedoOutlined` |
| Show | `EyeOutlined` |
| Move up, Move down | `ArrowUpOutlined`, `ArrowDownOutlined` |
| Duplicate | `CopyOutlined` |

The actions of a row are one `RowActions` in the last column:

- Every shown action is a link button with its icon and its text.
- With more than two actions, the rare ones (`rare`) go to a menu behind More actions, which is its icon alone, named by
  a `Tooltip` and an `aria-label`.
- An action that destroys or takes away (`danger`), such as Delete, Block or Revoke, is in the danger colour.
- An action that cannot be undone asks first (`confirm`): a shown one in a `Popconfirm`, one of the menu in a dialog,
  each with the action's name as its answer.
- An action the caller may not do is disabled and says why (`may`): a shown one in its tooltip, one of the menu under
  its name.

A kind of object shows its icon before its word (`KindWord`), and the same icon before its name where a list mixes
kinds: a flow `ApartmentOutlined`, an endpoint `ApiOutlined`, a mapping `SwapOutlined`, a test `ExperimentOutlined`, a
package's settings `ProfileOutlined`, its dependency versions `LockOutlined`, a folder's settings `SettingOutlined`, a
folder `FolderOutlined`, any other file `FileOutlined`, a person `UserOutlined`, a technical account `RobotOutlined`, a
plain value `FieldStringOutlined`, credentials `IdcardOutlined`, a key pair `FileProtectOutlined`, a token `KeyOutlined`.

## Status vocabulary

A status is a tag in its status's colour with its icon and its word (`StateTag status="…" text="…"`), never a colour or
an icon alone, and means the same on every screen. The icons of the states are theirs alone: no action takes one.

| Status | Icon | Means | Examples |
| --- | --- | --- | --- |
| `success` | `CheckCircleOutlined` | done, in line | Completed, Deployed, Added, Runs on *node* |
| `processing` | `SyncOutlined` | under way, or ahead | Running, Ahead *n*, Renamed |
| `warning` | `ExclamationCircleOutlined` | works, needs a look | Behind *n*, Deployed with changes since, Modified, Merge in progress |
| `error` | `CloseCircleOutlined` | failed or gone | Failed, Deleted |
| `default` | `MinusCircleOutlined` | none, unknown, stopped | Not running on *node*, Unknown, Other commit, Cancelled |

## Sizes, spacing and colour

- Every size, gap and colour is a token: `theme.useToken()` in code, `var(--ant-…)` in CSS. The default size sets them
  on an 8 px unit, with 14 px text.
- The text is Inter and code is JetBrains Mono, both bundled with the UI (`@fontsource-variable`), so every machine
  shows the same faces. Corners are 6 px, 10 px on cards. A focused control shows a ring in the primary colour.
- Cards and other blocks stand 16 px apart: `Flex gap="large"`, or the `marginLG` gutter of a `Row`.
- The theme's colours come from `ui/src/brand.ts`: `colorPrimary` and `colorInfo` are the mark's blue in the light
  mode and its blue on a dark ground in the dark mode, so links, info and the primary colour are one blue. In the dark
  mode a primary button's text is the mark's ink, because white is too faint on that light blue. The frame's palette of
  each mode, `FRAME_LIGHT` and `FRAME_DARK`, sets the page, the white (or, in the dark, raised) surfaces on it, the
  sunken fills, the lines, four steps of text and the muted states. That file holds the colours and nothing else.
- Every text passes WCAG AA (4.5 : 1) on every background it stands on, in both themes; `theme.browser.test.tsx`
  checks the theme's pairs. Only a disabled control's text is fainter.
- `ci/change_guard.py` rejects a hard-coded colour on a changed line anywhere but `ui/src/brand.ts`.

## Texts and languages

The UI speaks English, German, Czech and Russian; English is the default and the text shown wherever a translation is
missing. The header's language switch, also on the login page, changes the language at once and keeps the choice in the
browser; without a choice the UI follows the browser's languages.

- Every text a person reads has a key. A component shows it with `const { t } = useText()` and `t('users.block')`, a
  text with values as `t('users.block.question', { name })`, a text with markup with `rich` and its tags. A text named
  outside React, such as a screen's title or a reason kept for later, is `msg(id, values)`, shown later by `say`.
- The texts live in `ui/locales/<language>/<module>.json`, one file per module and language, flat, sorted, each key
  starting with the file's name and a dot. English holds every key; another language holds the keys it translates,
  each with the same values as English.
- A text is an ICU message: `{name}` takes a value; a count takes `{count, plural, one {…} other {…}}`, and Czech and
  Russian add their `few` and `many`. A list of names passed as a value reads "a, b or c" in the language. Never build
  a sentence from pieces: give the whole sentence a key.
- Dates are `instant(texts, iso)`, minutes in UTC in the language's form; numbers go through `texts.intl`.
- Names from data stay as they are: a user's, a package's, a flow's, a role's. The terms of
  `ui/locales/<language>/terms.md` stay in English in every language, with their capital letter. The heading of the endpoint
  form's group of connection settings is translated all the same, like the heading of the flow's group beside it.
- The labels, help texts, choices and tabs of an adapter's form are the adapter's own: a screen that draws the form
  asks the node for the adapter's translations and the platform's (`GET /admin/components/<scheme>/texts/<language>`)
  in the language shown, keeps them in a table of their own by scheme, never among the UI's texts, and shows the
  description's English for a key they lack, when there are none, and for a message that does not format. They are
  shown as text, with their tags as typed.
- Ant Design and ProComponents follow the language through `Rail8Theme`.
- Not translated: the node's own refusals, shown as it gave them, logs, the audit's rows, files in git, names of
  artifacts and the command line.
- `ci/change_guard.py` rejects a text written in place on a changed line of `ui/src/`, and a key English does not
  have. A string that only looks like words, such as a role's name, carries the comment `// untranslated:` with why.

## Both themes

`Rail8Theme` applies the light or the dark algorithm with the frame's palette of that mode; the header's switch changes it. A screen reads
colours from tokens only, so it needs nothing of its own for the dark theme.

## Pictures

`npm run pictures` in `ui/` takes each scene of the frame over fake data, at 1440×900 and 1920×1080, in both themes,
into `docs/ui/frame/`; `npm run pictures -- --pro` also takes the matching pages of the Pro demo into
`docs/ui/frame/pro/`. git ignores that folder: no picture of a screen is committed to `main`, so only the current
version of each picture is kept. The current set is the branch `pictures`, which holds one commit; the table below
links to it. The workflow `pictures` writes it over after a push to `main` that changes `ui/`, and carries the last
`pro/` over unless it is started by hand with `pro`. A change to a screen adds its scene to the script and shows its
pictures in the pull request: the session pushes them as one commit to a branch of its own, `pictures-<the pull
request's branch>`, links them from the pull request, and the workflow `pictures-cleanup` deletes that branch when the pull request closes, and its daily sweep deletes any left behind.

| Scene | Rail8 | Ant Design Pro |
| --- | --- | --- |
| Home | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/home-1440x900-light.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/workplace-1440x900-light.png) |
| List page | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/packages-1440x900-light.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/table-list-1440x900-light.png) |
| List page, searched | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/packages-search-1440x900-light.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/table-list-1440x900-light.png) |
| List page, empty | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/packages-empty-1440x900-light.png) | none |
| List page, dark | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/packages-1440x900-dark.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/table-list-1440x900-dark.png) |
| List page with a search form | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/messages-1440x900-light.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/table-list-1440x900-light.png) |
| Detail page | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/package-changes-1440x900-light.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/profile-advanced-1440x900-light.png) |
| Detail page with cards only | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/message-1440x900-light.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/profile-advanced-1440x900-light.png) |
| Detail page, dark | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/package-artifacts-1440x900-dark.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/profile-advanced-1440x900-dark.png) |
| Collapsed menu | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/menu-collapsed-1440x900-light.png) | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/pro/profile-advanced-collapsed-1440x900-light.png) |
| Canvas | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/canvas-1440x900-light.png) | none |
| Quick open | ![](https://raw.githubusercontent.com/subapavel/rail8/pictures/docs/ui/frame/quick-open-1440x900-light.png) | none |
