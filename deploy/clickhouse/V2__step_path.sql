-- ClickHouse schema V2: a row names its step by its path, the ids from the outermost call of a local process to the step joined
-- by '/', '' for the arrival, as Postgres's messages.step_path does. The column is renamed; no part is rewritten. Applied
-- again, as after a stop between the rename and the record of this version, it does nothing.
alter table message_rows rename column if exists step_name to step_path;
