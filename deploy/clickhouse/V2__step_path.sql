-- ClickHouse schema V2: a row names its step by its path, the ids from the outermost call of a local process to the step joined
-- by '/', '' for the arrival, as Postgres's messages.step_path does. The column is renamed; no part is rewritten.
alter table message_rows rename column step_name to step_path;
