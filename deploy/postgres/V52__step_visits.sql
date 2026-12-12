-- A token identifies only the winning insert. Older writers and historical rows have none.
alter table messages add column visit_token text;

create table trace_levels (
    flow text primary key,
    level text not null check (level in ('ERROR','DEBUG','TRACE')),
    expires_at timestamptz,
    check (level <> 'TRACE' or expires_at is not null)
);

create table trace_executions (
    id text primary key,
    message_id text not null,
    flow text not null,
    deployment jsonb not null,
    attempt integer not null check (attempt >= 1),
    level text not null check (level in ('ERROR','DEBUG','TRACE')),
    started_at timestamptz not null
);
create index trace_executions_message on trace_executions(message_id, started_at, id);
create index trace_executions_flow_time on trace_executions(flow, started_at, id);

create table trace_terminals (
    execution text primary key,
    ended_at timestamptz not null,
    outcome text not null check (outcome in ('returned','threw')),
    cause text
);
create index trace_terminals_age on trace_terminals(ended_at);

-- Arrival has no execution. A reconstructed worker input belongs to the worker's execution.
create table trace_visits (
    id text primary key,
    execution text,
    flow text not null,
    message_id text not null,
    output_message text,
    ordinal bigint not null,
    step integer not null,
    path text not null,
    kind text not null,
    started_at timestamptz not null,
    duration_ns bigint not null,
    outcome text not null,
    discarded boolean not null,
    cause text,
    unique (execution, ordinal)
);
create index trace_visits_owner on trace_visits(message_id, execution);
create index trace_visits_child on trace_visits(output_message, execution) where output_message is not null;
create index trace_visits_age on trace_visits(started_at);

create table trace_versions (
    id bigint generated always as identity primary key,
    node text not null,
    journal_id uuid not null,
    tenant_key integer not null,
    segment bigint not null,
    position bigint not null,
    length bigint not null,
    body_id text not null,
    step integer not null,
    part text not null,
    source_segment bigint not null,
    source_position bigint not null,
    unique (node, journal_id, source_segment, source_position),
    unique (node, journal_id, segment, position)
);

-- A single insert makes both descriptors and their entitled references visible together.
create table trace_details (
    visit text primary key references trace_visits on delete cascade,
    input jsonb,
    output jsonb,
    input_version bigint references trace_versions,
    output_version bigint references trace_versions,
    log jsonb not null,
    check (input_version is null or input is not null),
    check (output_version is null or output is not null)
);
create index trace_details_inputs on trace_details(input_version) where input_version is not null;
create index trace_details_outputs on trace_details(output_version) where output_version is not null;
