-- ClickHouse schema V1: the message history the feed ships from Postgres's messages (stream history). Every table is derived
-- and can be rebuilt from Postgres; each carries the source row's tx. Every table is partitioned by the day of the message's
-- arrival and keeps 31 days, dropping whole days. A repeated insert under one token stores nothing again, in the tables the
-- views fill too; copies beyond the window are collapsed by the row key when ClickHouse merges.

-- every row of messages, with its message's arrival time
create table if not exists message_rows (
  id String, step Int32, attempt Int32,
  arrived_at DateTime64(6, 'UTC') codec(Delta, ZSTD(1)),
  flow LowCardinality(String), step_name LowCardinality(String), outcome LowCardinality(String),
  error String, started_at DateTime64(6, 'UTC') codec(Delta, ZSTD(1)), wall_ns Int64, cpu_ns Int64,
  headers String, props String, keys Map(String, String), log String,
  body_hash String, hash_algorithm LowCardinality(String), body_key String, body_size Int64, versions String,
  tx UInt64 codec(Delta, ZSTD(1))
) engine = ReplacingMergeTree
partition by toDate(arrived_at) order by (arrived_at, id, attempt, step)
ttl toDateTime(arrived_at) + toIntervalDay(31)
settings non_replicated_deduplication_window = 1000, ttl_only_drop_parts = 1;

-- the Messages list: one row a message, newest first
create table if not exists message_arrivals (
  started_at DateTime64(6, 'UTC') codec(Delta, ZSTD(1)), id String, flow LowCardinality(String),
  tx UInt64 codec(Delta, ZSTD(1))
) engine = ReplacingMergeTree
partition by toDate(started_at) order by (started_at, id)
ttl toDateTime(started_at) + toIntervalDay(31)
settings non_replicated_deduplication_window = 1000, ttl_only_drop_parts = 1;

create materialized view if not exists message_arrivals_mv to message_arrivals as
  select arrived_at as started_at, id, flow, tx from message_rows where step = 0 and attempt = 1;

-- the rows the status needs: failures and later attempts
create table if not exists message_attempts (
  arrived_at DateTime64(6, 'UTC') codec(Delta, ZSTD(1)), id String, attempt Int32, step Int32,
  outcome LowCardinality(String), flow LowCardinality(String), tx UInt64 codec(Delta, ZSTD(1))
) engine = ReplacingMergeTree
partition by toDate(arrived_at) order by (arrived_at, id, attempt, step)
ttl toDateTime(arrived_at) + toIntervalDay(31)
settings non_replicated_deduplication_window = 1000, ttl_only_drop_parts = 1;

create materialized view if not exists message_attempts_mv to message_attempts as
  select arrived_at, id, attempt, step, outcome, flow, tx from message_rows where outcome = 'failed' or attempt > 1;
