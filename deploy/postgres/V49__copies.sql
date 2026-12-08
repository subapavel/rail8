-- The working copies of the packages: one person's copy of one package, kept by the node behind the admin API. A copy is the
-- commit it stands on and each file its developer changed, whole; what the package's repository already has is read from each
-- node's object cache, which is no state. Losing these rows loses unfinished work, never a message.
--
-- Words: head is the commit a copy stands on; upstream the branch's commit in the repository at the copy's last fetch. Work is
-- head with the changed files on top. Every path is relative to the package's folder.

-- The installation's one row of the copies: no row, and copies are off. An administrator sets it; every open and save takes its
-- lock last in its transaction and checks the installation's limits there, exactly.
create table copy_pool (
    id           boolean primary key default true check (id),
    -- open: copies are opened and saved; closed: they are only read, discarded and removed
    state        text   not null check (state in ('open', 'closed')),
    -- the git base and the package's folder every node of the copies reads; a node whose own differ answers no copy
    base         text   not null check (octet_length(base) between 1 and 2000),
    folder       text   not null check (octet_length(folder) <= 500),
    -- the branch copies are opened on
    branch       text   not null check (branch ~ '^refs/heads/' and octet_length(branch) <= 200),
    set_by       bigint not null references users (id),
    set_at       timestamptz not null,
    -- the rows of copies and the sum of their bytes, kept in each transaction that changes them
    copies       int    not null default 0 check (copies between 0 and 1000),
    bytes        bigint not null default 0 check (bytes >= 0),
    -- the bytes saved in the minute that began at minute_from, and in the hour that began at hour_from
    minute_from  timestamptz not null,
    minute_bytes bigint not null default 0 check (minute_bytes >= 0),
    hour_from    timestamptz not null,
    hour_bytes   bigint not null default 0 check (hour_bytes >= 0)
);

-- The saves of each person in the minute that began at minute_from, and their bytes: a removal of a copy keeps them.
create table copy_rates (
    owner_id    bigint primary key references users (id),
    minute_from timestamptz not null,
    saves       int    not null default 0 check (saves >= 0),
    bytes       bigint not null default 0 check (bytes >= 0)
);

create table copies (
    id          bigint generated always as identity primary key,
    repository  text   not null check (repository ~ '^[A-Za-z0-9_][A-Za-z0-9._-]{0,99}$'),
    -- a person; a hand-over changes it
    owner_id    bigint not null references users (id),
    branch      text   not null check (branch ~ '^refs/heads/' and octet_length(branch) <= 200),
    head        text   not null check (head ~ '^[0-9a-f]{40}$'),
    upstream    text   not null check (upstream ~ '^[0-9a-f]{40}$'),
    fetched_at  timestamptz not null,
    -- one more in every transaction that changes the copy: what a reader saw is named by it
    rev         bigint not null default 0 check (rev >= 0),
    -- the numbering of the observations of the branch: the last one asked for and the last one taken
    asked       bigint not null default 0 check (asked >= 0),
    taken       bigint not null default 0 check (taken >= 0),
    -- the rows of copy_files
    changed     int    not null default 0 check (changed between 0 and 1000),
    -- the bytes of the content of copy_files
    bytes       bigint not null default 0 check (bytes between 0 and 33554432),
    -- the last hand-over: from whom, by whom, when
    handed_from bigint references users (id),
    handed_by   bigint references users (id),
    handed_at   timestamptz,
    created_at  timestamptz not null,
    -- the last change
    touched_at  timestamptz not null,
    unique (repository, owner_id)
);
create index copies_owner on copies (owner_id);

-- One row for each path whose content at work differs from head's.
create table copy_files (
    copy_id bigint not null references copies (id) on delete cascade,
    path    text   not null check (octet_length(path) between 1 and 512),
    -- the whole file; null: deleted
    content bytea  check (octet_length(content) <= 1048576),
    -- git's id of content: the path's tag
    blob    text   check (blob ~ '^[0-9a-f]{40}$'),
    -- git's id of the path at head; null: no file there
    base    text   check (base ~ '^[0-9a-f]{40}$'),
    check ((content is null) = (blob is null)),
    check (blob is distinct from base),
    primary key (copy_id, path)
);
