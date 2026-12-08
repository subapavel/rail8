-- A row of messages names its step by its path: the ids from the outermost call of a local process to the step, joined by
-- '/', and '' for the arrival. The column is renamed, nothing else: no row is rewritten and no index rebuilt, and a row written
-- before keeps the step's name of its time.
alter table messages rename column step_name to step_path;

-- What people read for each path of a flow, one document per flow and commit it was deployed from ('' for a deploy with no
-- origin). labels maps each path of the expanded flow to its chain, the outermost call first: [{name, type, process?}, ...],
-- name null for a step without one. A deploy writes the documents of the flows it runs and retires the others of its package;
-- retention deletes a document retired longer ago than the history's max age that no message in work or dlq was recorded under.
create table step_labels (
    flow       text        not null,
    commit     text        not null,
    labels     jsonb       not null,
    written_at timestamptz not null,
    retired_at timestamptz,
    primary key (flow, commit)
);
