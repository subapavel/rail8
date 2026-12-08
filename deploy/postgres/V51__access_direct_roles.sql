-- The direct roles and the format of the access model. Today's table of roles keeps its rows and becomes the direct roles: a
-- built-in role a user holds over the whole installation without an end. Each gets an id from the sequence that also numbers
-- the assignments, so one id names either, and an optional note. The bridge's marker keeps its row under a new name. The format
-- is the one row every node reads with each admin request: a node whose build enforces a lower format refuses the request.
alter table role_assignments rename to direct_roles;
create sequence assignment_ids;
alter table direct_roles add column id bigint not null default nextval('assignment_ids'),
                         add column note text check (length(note) <= 256);
create unique index direct_roles_id on direct_roles (id);
alter table admin_bridge rename to bridge_marker;
create table access_format (one boolean primary key default true check (one), format int not null check (format >= 0));
insert into access_format values (true, 0);
