-- The record of what runs, per flow, beside the record per package, which stays in use: nothing writes or reads these tables
-- yet. Every write of the record is one transaction under the pool's advisory lock that raises deploy_pool.generation by one.
--
-- ran_since: empty while ran holds every flow ever deployed here; once a write forgot some, the latest last_at it forgot.
alter table deploy_pool add column ran_since timestamptz;

-- One row per running flow ("<package>/<flow>"), naming the commit it runs. written is the generation of the last line written
-- for it. out_of_order and out_of_order_reason are room for a later design: nothing sets or reads them.
create table deployed_flows (
    flow                text        primary key check (flow ~ '^[^/[:space:]]+/[^/[:space:]]+$'),
    repository          text        not null,
    root                text        not null,
    commit              text        not null check (commit ~ '^[0-9a-f]{40}$'),
    commit_at           timestamptz not null,
    commit_subject      text        not null check (length(commit_subject) <= 200),
    content             text        not null check (content ~ '^sha256:[0-9a-f]{64}$'),
    delivery            text        not null check (delivery in ('sync', 'at-most-once', 'at-least-once')),
    written             bigint      not null check (written > 0),
    deployed_at         timestamptz not null,
    deployed_by         text        not null,
    out_of_order        boolean,
    out_of_order_reason text
);

-- One mark per flow that only drains: a copy of the at-least-once row it ran under when a write removed it or gave it another
-- delivery. marked is the generation of that write. While its mark exists the flow's messages are still admitted; it ends once
-- no work row of the flow is left and no admitted write of it is open.
create table draining_flows (
    flow       text        primary key check (flow ~ '^[^/[:space:]]+/[^/[:space:]]+$'),
    repository text        not null,
    root       text        not null,
    commit     text        not null check (commit ~ '^[0-9a-f]{40}$'),
    content    text        not null check (content ~ '^sha256:[0-9a-f]{64}$'),
    marked     bigint      not null check (marked > 0),
    marked_at  timestamptz not null
);

-- The connections each running flow (holder 'flow') and each mark (holder 'drain') uses. polled is the place a polling sender
-- polls, as the component names it.
create table flow_connection_uses (
    holder     text    not null check (holder in ('flow', 'drain')),
    flow       text    not null,
    step       text    not null,
    connection text    not null,
    direction  text    not null check (direction in ('in', 'out')),
    adapter    text    not null,
    address    boolean not null,
    polled     text,
    primary key (holder, flow, step, connection, direction)
);

-- Each flow ever deployed here, with its first and its last deploy line; a removal writes nothing here. Past the store's limit a
-- write forgets the oldest by last_at that have no row in deployed_flows.
create table ran (
    flow     text        primary key,
    first_at timestamptz not null,
    last_at  timestamptz not null
);
create index ran_last_at on ran (last_at, flow);

-- What each node runs, written by that node alone, about itself: a row for a flow it runs and a row for a drain. A node replaces
-- its rows whole in one transaction with its row of node_reports, which says that its rows are complete for its epoch, and only
-- while its row in nodes carries that epoch with a lease nobody released; the same transaction deletes the rows and reports of
-- every node whose epoch moved on or whose lease was released. Only listings read these two tables.
create table node_flows (
    node        text        not null,
    flow        text        not null,
    part        text        not null check (part in ('flow', 'drain')),
    epoch       bigint      not null,
    commit      text        check (commit ~ '^[0-9a-f]{40}$'),
    written     bigint      not null,
    state       text        not null check (state in ('RUNNING', 'FAILED')),
    reason      text        check (length(reason) <= 500),
    reported_at timestamptz not null,
    primary key (node, flow, part)
);
create index node_flows_flow on node_flows (flow);

create table node_reports (
    node        text        primary key,
    epoch       bigint      not null,
    reported_at timestamptz not null
);
