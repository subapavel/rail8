-- The working copies of the packages: one person's copy of one package, kept by the node behind the admin API. A copy is the
-- commit it stands on and each file its developer changed, whole; what the package's repository already has is read from each
-- node's object cache, which is no state. Losing these rows loses unfinished work, never a message.
--
-- Words: head is the commit a copy stands on; fork the newest commit of head's history the repository is known to have; upstream
-- the branch's commit in the repository at the copy's last fetch. Work is head with the changed files on top. Every path is
-- relative to the package's folder.
create table copies (
    id          bigint generated always as identity primary key,
    repository  text   not null check (repository ~ '^[A-Za-z0-9_][A-Za-z0-9._-]{0,99}$'),
    -- a person; a hand-over changes it
    owner_id    bigint not null references users (id),
    branch      text   not null check (branch ~ '^refs/heads/' and octet_length(branch) <= 200),
    head        text   not null check (head ~ '^[0-9a-f]{40}$'),
    fork        text   not null check (fork ~ '^[0-9a-f]{40}$'),
    upstream    text   not null check (upstream ~ '^[0-9a-f]{40}$'),
    fetched_at  timestamptz not null,
    -- commits made in the copy that the repository is not known to have
    ahead       int    not null default 0 check (ahead between 0 and 100),
    -- the rows of copy_files
    changed     int    not null default 0 check (changed between 0 and 2000),
    -- the bytes of the content of copy_files
    bytes       bigint not null default 0 check (bytes between 0 and 33554432),
    -- the saves of the minute that began at rate_from, and their bytes: every node counts them here
    rate_from   timestamptz not null,
    rate_saves  int    not null default 0,
    rate_bytes  bigint not null default 0,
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
