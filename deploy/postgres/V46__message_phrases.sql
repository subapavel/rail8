-- A failed step's phrase, beside its row of messages: {namespace, scheme?, code, template, values, refs, cause?}, at most 8 KiB.
-- A screen translates it and shows its references by their names; messages.error keeps the English text as before. Only a
-- failure that carries a phrase has a row, so a batch without one writes nothing here. No foreign key to messages: the
-- retention job deletes both in one statement.
create table message_phrases (
    id      text  not null,
    step    int   not null,
    attempt int   not null,
    phrase  jsonb not null,
    primary key (id, step, attempt)
);

-- The parked attempt's phrase. Nullable, with no default, so the add rewrites nothing.
alter table dlq add column phrase jsonb;
comment on column dlq.phrase is 'null: the parked failure carries no phrase, or it was parked before this version.';
