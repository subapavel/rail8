-- A name for people beside each object of the configuration, and the kind partner.
--
-- Every row carries a name, unique by its fold among the rows of its kind and scope that are not removed: a partner's in
-- the environment (scope ''), a system's under its partner (scope the partner's key, or '' for none), a connection's in its
-- system (scope the system's key). The fold is computed by the store. A removed row, one whose removal is in force, keeps
-- its last name and frees it. A system's partner is the key of a partner row, held by row locks, not by a foreign key.
-- Names, descriptions and partners are never part of a body: changing them raises no generation.
--
-- A database holding configuration rows is rebuilt, since each row needs a name.
alter table config_objects
    drop constraint config_objects_kind_check,
    drop constraint config_objects_check,
    add column name        text not null,
    add column name_fold   text not null,
    add column description text,
    add column partner     text,
    add column scope       text not null,
    add constraint config_objects_kind_check check (kind in ('connection', 'system', 'partner')),
    add constraint config_objects_key check (
        kind = 'connection' and key ~ '^(?!(rail8|subscribers|by-agreement)/)[a-z][a-z0-9-]{0,63}(/[a-z][a-z0-9-]{0,63}){1,2}$'
        or kind = 'system' and key ~ '^(?!(rail8|subscribers|by-agreement)(/|$))[a-z][a-z0-9-]{0,63}(/[a-z][a-z0-9-]{0,63})?$'
        or kind = 'partner' and key ~ '^(?!(rail8|subscribers|by-agreement)$)[a-z][a-z0-9-]{0,63}$'),
    add constraint config_objects_name check (char_length(name) between 1 and 100 and char_length(name_fold) between 1 and 400),
    add constraint config_objects_description check (char_length(description) between 1 and 1000),
    add constraint config_objects_partner check (partner is null or kind = 'system'),
    add constraint config_objects_scope check (kind <> 'partner' or scope = '');

create unique index config_objects_name_unique on config_objects (kind, scope, name_fold) where not (version > 0 and body is null);
-- The systems that name a partner, read by a partner's removal.
create index config_objects_partner on config_objects (partner) where partner is not null;

alter table config_history
    drop constraint config_history_change_check,
    add constraint config_history_change_check check (change in ('save', 'import', 'discard', 'activate', 'stop', 'start', 'name', 'move'));
