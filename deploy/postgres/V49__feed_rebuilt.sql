-- The feed's largest-tx check: a holder that newly takes a stream compares the largest tx ClickHouse holds with what it shipped;
-- a larger one means the database was restored to an earlier state, and the rows above shipped are removed from ClickHouse.
-- A rebuild ships everything again from shipped = 0 while ClickHouse still holds what it shipped before, so it stores here the
-- end of what had been shipped, and the check compares with the larger of the two. The undo after a changed history removes only
-- the rows above the larger of the two, so the rows shipped before the rebuild stay, Postgres may no longer hold them. It returns
-- to 0 once shipped passes it, and when a renumber starts the stream again.
alter table feed_streams add column rebuilt bigint not null default 0;
