-- The party takes the place of the partner in every stored value: the role partner-administrator is party-administrator, the
-- kind of configuration objects partner is party, and the audit names the action config.parties and the subjects
-- config/party/<key>. Columns keep their names.
--
-- A party's row is bound under the secret store's key over its kind, which this file cannot bind again, so a database that
-- holds a party is rebuilt: the migration stops there and changes nothing.
do $$
begin
    if exists (select 1 from config_objects where kind = 'partner') then
        raise exception 'the configuration holds parties stored under the kind partner, whose bindings name it: rebuild the database. '
            'The quickstart, from the repository root: docker compose down -v, then docker compose up -d --build and deploy the demo again. '
            'The stack of deploy/compose, from that folder: docker compose --profile history --profile kafka down -v, then docker compose up -d --build';
    end if;
end $$;

alter table role_assignments drop constraint role_assignments_role_check;
update role_assignments set role = 'party-administrator' where role = 'partner-administrator';
alter table role_assignments add constraint role_assignments_role_check check (role in ('administrator', 'developer', 'operator',
    'message-bodies', 'secret-administrator', 'connection-administrator', 'party-administrator'));

alter table config_objects
    drop constraint config_objects_kind_check,
    drop constraint config_objects_key,
    drop constraint config_objects_scope,
    add constraint config_objects_kind_check check (kind in ('connection', 'system', 'party')),
    add constraint config_objects_key check (
        kind = 'connection' and key ~ '^(?!(rail8|subscribers|by-agreement)/)[a-z][a-z0-9-]{0,63}(/[a-z][a-z0-9-]{0,63}){1,2}$'
        or kind = 'system' and key ~ '^(?!(rail8|subscribers|by-agreement)(/|$))[a-z][a-z0-9-]{0,63}(/[a-z][a-z0-9-]{0,63})?$'
        or kind = 'party' and key ~ '^(?!(rail8|subscribers|by-agreement)$)[a-z][a-z0-9-]{0,63}$'),
    add constraint config_objects_scope check (kind <> 'party' or scope = '');

update config_history set kind = 'party' where kind = 'partner';
update audit set action = 'config.parties' where action = 'config.partners';
update audit set subject = 'config/party/' || substr(subject, length('config/partner/') + 1) where subject like 'config/partner/%';
