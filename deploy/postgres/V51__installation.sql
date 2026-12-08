-- The installation this database serves: its name, written by the first node that starts over the database. A node whose
-- RAIL8_INSTALLATION is another name does not start over it. One row at most.
create table installation (
    one  boolean primary key default true check (one),
    name text    not null
);
