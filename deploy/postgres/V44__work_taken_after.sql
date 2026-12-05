-- Which completion handed a row out by the same-key fast path: the completed row's seq and its holder's token. A fast path sent
-- again after its answer was lost finds the row it leased by them and answers it again as the same hand-out. Nullable, with no
-- default and no index, so the add rewrites nothing and the fast path's update stays HOT. No CHECK: it would scan work.
alter table work add column taken_after_seq bigint, add column taken_after_attempts int;
comment on column work.taken_after_seq is 'null: handed out by a claim or an insert, or before this version; a set value is cleared only by the next claim, is meaningful only while locked_by is set, and may name a row long deleted.';
comment on column work.taken_after_attempts is 'null: handed out by a claim or an insert, or before this version; a set value is cleared only by the next claim, is meaningful only while locked_by is set, and may name a row long deleted.';
