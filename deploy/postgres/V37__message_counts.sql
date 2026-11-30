-- The counts by status of the list of recent messages (GET /admin/message-status-counts) in one statement over the list's
-- own rows: the arrivals read from one index alone, and every failed or retried row read from a second one. Runs while no
-- node serves; writes to `messages` would wait from the drop to the commit. A start that fails here is repaired by
-- rebuilding the database (`docker compose down -v`) before the first production run.

-- An index is read alone only where vacuum has marked the table's pages all-visible: the table is due for a vacuum after
-- 500 000 inserted rows, not after 20 % of it is new. It overwrites an operator's own value of these two parameters.
alter table messages set (autovacuum_vacuum_insert_scale_factor = 0, autovacuum_vacuum_insert_threshold = 500000);
-- The old arrivals index of this `messages`, found through the table it belongs to and dropped by its schema's name, so that
-- no index of that name in another schema on the search path is reached. Without it the migration fails and changes nothing.
do $$
declare
    old record;
begin
    select n.nspname, c.relname into old
    from pg_index i join pg_class c on c.oid = i.indexrelid join pg_namespace n on n.oid = c.relnamespace
    where i.indrelid = 'messages'::regclass and c.relname = 'messages_arrivals';
    if not found then
        raise exception 'messages has no index messages_arrivals: this database is not at V36 as V37 expects; rebuild it (docker compose down -v)';
    end if;
    execute format('drop index %I.%I', old.nspname, old.relname);
end
$$;
-- The arrivals of first attempts by start and id, with the flow and the step name the list's filter and the status need, so
-- the list's rows are read from the index alone.
create index messages_arrivals on messages (started_at, id) include (flow, step_name) where step = 0 and attempt = 1;
-- The rows of failed steps and of retries: all the status's last rule reads. Led by the start, so a new row's entry lands near
-- the index's right edge.
create index messages_attempts on messages (started_at, id, attempt) include (outcome) where outcome = 'failed' or attempt > 1;
