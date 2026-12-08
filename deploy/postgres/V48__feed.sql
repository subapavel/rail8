-- The feed to ClickHouse reads messages in the order of the transactions that inserted them. tx is the id of the transaction
-- that inserted the row, filled by the default: the statements that insert name their columns and do not change. The column
-- is added without a default first: the default's function is stable, so added in one step it would be stored once as the
-- value every earlier row reads, the migration's own transaction. Added in two, the add rewrites no row, rows from before this
-- version keep tx null, and the feed ships them once by a walk over the primary key. The indexes the feed reads by are built by the feed itself,
-- concurrently, never here.
alter table messages add column tx bigint;
alter table messages alter column tx set default (pg_current_xact_id()::text::bigint);

-- The feed's state, one row a stream. Every committed row of the stream's table with tx <= shipped is in ClickHouse.
create table feed_streams (
    stream           text primary key,
    shipped          bigint  not null default 0,
    -- upper end of the batch being sent; null when none
    pending          bigint,
    -- a random value, drawn anew by a rebuild and by a changed history; part of every insert's token
    epoch            text    not null,
    -- set when the history changed; nothing ships until the undo is done
    undo_at          timestamptz,
    -- '<system identifier>/<timeline>' of the database that numbered shipped
    origin           text,
    backfill_done    boolean not null default false,
    -- primary key of the last row the backfill shipped, a JSON object of the key columns
    backfill_key     text,
    -- last key of the backfill batch being sent; null when none
    backfill_pending text,
    -- node id of the node that ships this stream, and until when, by the database's clock
    holder           text,
    lease_until      timestamptz,
    -- when shipped last moved
    shipped_at       timestamptz,
    -- rows retention deleted before they were shipped, and rows the operator skipped
    dropped          bigint  not null default 0,
    -- rows shipped without their message's arrival row
    orphans          bigint  not null default 0,
    -- last failure, null after a success
    error            text,
    error_at         timestamptz
) with (fillfactor = 50);
