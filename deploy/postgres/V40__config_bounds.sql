-- Every row of the configuration is one the store reads.
--
-- Size: a stored body holds at most 131,072 bytes as Postgres renders it, the text the store reads, whose reader reads at
-- most 131,072 characters. A save writes at most 65,536 bytes of canonical JSON; Postgres renders that with one space after
-- each colon and comma between members, so in fewer than twice as many bytes, and every body a save writes fits.
--
-- Times: a draft has the time it was saved, a version in force the time it was activated, and a consent the time it was
-- given: every write that sets one sets its time.
alter table config_objects
    add constraint config_objects_body_size check (octet_length(body::text) <= 131072),
    add constraint config_objects_draft_size check (octet_length(draft::text) <= 131072),
    add constraint config_objects_draft_at check (draft is null or draft_at is not null),
    add constraint config_objects_activated_at check (version = 0 or activated_at is not null),
    add constraint config_objects_consent_at check (consent is null or consent_at is not null);

alter table config_history
    add constraint config_history_body_size check (octet_length(body::text) <= 131072);
