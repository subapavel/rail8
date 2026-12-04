-- The rounds of an input in ROUNDS. Whether a round is regular is computed from last_slot and started_at with the schedule, so
-- round_regular goes. round_run_now records whether the current holding's grant consumed a run now: a holding released with no
-- round (by its holder, or by a tick as an orphan) makes that run now pending again.
alter table inputs drop column round_regular;
alter table inputs add column round_run_now boolean not null default false;
