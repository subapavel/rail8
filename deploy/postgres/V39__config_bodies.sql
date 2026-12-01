-- A stored body of the configuration is SQL NULL or a JSON object: the body in force and the draft of each object, and the
-- body of each activation of the history. In the history a body and its format are both SQL NULL or neither: a removal
-- kept, or a row of another change, holds neither.
alter table config_objects
    add constraint config_objects_body_object check (body is null or jsonb_typeof(body) = 'object'),
    add constraint config_objects_draft_object check (draft is null or jsonb_typeof(draft) = 'object');

alter table config_history
    add constraint config_history_body_object check (body is null or jsonb_typeof(body) = 'object'),
    add constraint config_history_body_format check ((body is null) = (format is null));
