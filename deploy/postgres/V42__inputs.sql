-- The exclusive right to receive on an input that runs on one node at a time (a lasting connection, or rounds on a schedule):
-- one row per place, the place being the connection's key and the input's place fields. A node holds a row as one incarnation
-- (holder_node, holder_epoch, the node's row in nodes) under a token from input_holdings, which is never given twice, also after
-- the row is deleted and made again. The holding has no lifetime of its own: it lasts until its holder releases it by its exact
-- token, or a join of the same node id stamps it free (free_after: no grant before the old incarnation's lease end), or the
-- holder's row in nodes is released or replaced, after which another node may take it.
create sequence input_holdings;

create table inputs (
    place          text        primary key,
    flow           text        not null,                -- <package>/<flow> that the last deploy gave this place
    revision       text        not null,                -- that flow's hash in that deploy: a grant goes to a node that runs it
    mode           text        not null check (mode in ('connection', 'rounds')),
    gone           boolean     not null default false,  -- no deployed flow uses this place any more: never granted
    holder_node    text,                                -- the holder, all three null when the row is free
    holder_epoch   bigint,
    holding        bigint,
    free_after     timestamptz,                         -- no grant before it
    schedule       text,                                -- rounds: the canonical schedule block
    plan           bigint      not null default 0,      -- rounds: raised by a schedule change, a pause or a resume
    last_slot      timestamptz,                         -- rounds: the last regular slot a round consumed
    next_at        timestamptz,                         -- rounds: when the next round, of any kind, is due
    run_now        boolean     not null default false,  -- rounds: a run now is pending
    paused         boolean     not null default false,  -- rounds
    round_regular  boolean,                             -- rounds: the running round's kind
    started_at     timestamptz,                         -- rounds: the running round's start
    last_start     timestamptz,                         -- the last round to finish
    last_end       timestamptz,
    last_found     bigint,
    last_delivered bigint,
    last_outcome   text,
    last_error     text        check (char_length(last_error) <= 1000),
    failures       int         not null default 0,      -- rounds that failed in a row
    check ((holder_node is null) = (holder_epoch is null) and (holder_node is null) = (holding is null))
);
