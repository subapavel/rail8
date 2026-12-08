-- Who may do what: roles of one's own, teams with their administrators, groups with their members and the directory's groups
-- mapped to them, assignments of a role over a scope to a user or a group, protected objects, and the names each team owns.
-- The built-in roles and their actions are in the code; a row names an action or a kind by its id, checked for form here and
-- read by each node, which gives nothing for an id it does not know.
create table roles (
  id text primary key check (id ~ '^[a-z][a-z0-9-]{1,63}$'),
  title text not null check (length(title) between 1 and 128),
  description text not null default '' check (length(description) <= 1024),
  actions text[] not null check (cardinality(actions) <= 256),
  version bigint not null default 1,
  changed_at timestamptz not null, changed_by text not null);
create table teams (
  name text primary key check (name ~ '^[a-z][a-z0-9-]{1,63}$'),
  title text not null default '' check (length(title) <= 128),
  delegated_roles text[] not null default '{}' check (cardinality(delegated_roles) <= 32),
  created_at timestamptz not null, created_by text not null);
create table team_administrators (
  team text not null references teams (name), user_id bigint not null references users (id),
  set_at timestamptz not null, set_by text not null, primary key (team, user_id));
create index team_administrators_user on team_administrators (user_id);
create table groups (
  id bigint generated always as identity primary key,
  name text not null unique check (name ~ '^[a-z][a-z0-9-]{1,63}$'),
  title text not null default '' check (length(title) <= 128),
  team text references teams (name),
  created_at timestamptz not null, created_by text not null);
create index groups_team on groups (team) where team is not null;
-- A membership by hand (source rail8) or from a directory's group (support) at a sign-in through a provider; confirmed_at is the
-- last sign-in that carried it.
create table group_members (
  group_id bigint not null references groups (id), user_id bigint not null references users (id),
  source text not null check (source = 'rail8' or source ~ '^oidc:[a-z][a-z0-9-]{0,31}$'),
  support text not null default '' check (length(support) <= 256),
  added_at timestamptz not null, added_by text not null,
  confirmed_at timestamptz,
  primary key (group_id, user_id, source, support),
  check ((source = 'rail8') = (support = '')), check ((source = 'rail8') = (confirmed_at is null)));
create index group_members_user on group_members (user_id);
create table group_mappings (
  provider text not null check (provider ~ '^[a-z][a-z0-9-]{0,31}$'),
  directory_group text not null check (length(directory_group) between 1 and 256),
  group_id bigint not null references groups (id),
  set_at timestamptz not null, set_by text not null,
  primary key (provider, directory_group, group_id));
create index group_mappings_group on group_mappings (group_id);
-- How long a directory's membership counts after the last sign-in that confirmed it.
create table directory_age (one boolean primary key default true check (one),
  max_age interval not null check (max_age between interval '1 hour' and interval '30 days'));
insert into directory_age values (true, interval '24 hours');
-- An assignment: to a user or a group, a built-in role or one of one's own, over the scope [@team/][kind:]pattern, made by a
-- team's administrator when managed_by is set. A built-in role of a user over * without an end is a direct role instead.
create table assignments (
  id bigint primary key default nextval('assignment_ids'),
  user_id bigint references users (id), group_id bigint references groups (id),
  role text check (role in ('developer', 'operator', 'message-bodies', 'secret-administrator',
                            'connection-administrator', 'party-administrator')),
  own_role text references roles (id),
  team text references teams (name),
  kind text check (kind ~ '^[a-z][a-z0-9.-]{0,63}$'),
  pattern text not null check (length(pattern) between 1 and 257 and pattern !~ '[[:cntrl:]]'),
  managed_by text references teams (name),
  not_after timestamptz, note text check (length(note) <= 256),
  granted_at timestamptz not null, granted_by text not null,
  check (num_nonnulls(user_id, group_id) = 1), check (num_nonnulls(role, own_role) = 1),
  check (kind is not null or pattern like '%*' and pattern not like '%/%'),
  check (managed_by is null or (team is not null and team = managed_by)),
  check (not (user_id is not null and role is not null and team is null and kind is null
              and pattern = '*' and not_after is null)));
create unique index assignments_one on assignments (coalesce(user_id, 0), coalesce(group_id, 0), coalesce(role, ''),
  coalesce(own_role, ''), coalesce(team, ''), coalesce(kind, ''), pattern, coalesce(managed_by, ''));
create index assignments_user on assignments (user_id) where user_id is not null;
create index assignments_group on assignments (group_id) where group_id is not null;
create index assignments_own_role on assignments (own_role) where own_role is not null;
create index assignments_managed_by on assignments (managed_by) where managed_by is not null;
-- A protected object: a change of it, or of a child that carries no mark of its own, is covered only by a scope that names it.
create table protected_objects (
  kind text not null check (kind ~ '^[a-z][a-z0-9.-]{0,63}$'),
  name text not null check (length(name) between 1 and 256 and name !~ '[[:cntrl:]]'),
  note text check (length(note) <= 256),
  marked_at timestamptz not null, marked_by text not null, primary key (kind, name));
-- What a team owns: the objects of a kind whose name is the pattern, or begins with it when it ends in *.
create table owner_marks (
  kind text not null check (kind ~ '^[a-z][a-z0-9.-]{0,63}$'),
  pattern text not null check (length(pattern) between 1 and 257 and pattern !~ '[[:cntrl:]]'),
  team text not null references teams (name),
  set_at timestamptz not null, set_by text not null, primary key (kind, pattern));
create index owner_marks_team on owner_marks (team);
-- The team whose administration an audit row records; empty on every other row.
alter table audit add column team text;
create index audit_team_at on audit (team, at) where team is not null;
