-- Roles, permissions and groups for marlin-access (DatabaseAccessSource).
-- At startup Marlin inserts the names your code uses into marlin_roles, marlin_permissions and
-- marlin_groups. Grant them with AccessAdmin, or with plain SQL in a later migration.

create table marlin_roles (
    name varchar(200) primary key
);

create table marlin_permissions (
    name varchar(200) primary key
);

-- kind is 'role' or 'permission'; stored groups keep their members in marlin_group_members.
create table marlin_groups (
    name varchar(200) not null,
    kind varchar(20) not null,
    stored boolean not null,
    primary key (name, kind)
);

-- Members of stored groups.
create table marlin_group_members (
    group_name varchar(200) not null,
    kind varchar(20) not null,
    member varchar(200) not null,
    primary key (group_name, kind, member)
);

-- subject is the caller's id: the token's sub claim.
create table marlin_user_roles (
    subject varchar(200) not null,
    role varchar(200) not null,
    primary key (subject, role)
);

-- Holding role also grants inherits (ADMIN inherits SUPPORT).
create table marlin_role_inherits (
    role varchar(200) not null,
    inherits varchar(200) not null,
    primary key (role, inherits)
);

create table marlin_role_permissions (
    role varchar(200) not null,
    permission varchar(200) not null,
    primary key (role, permission)
);

-- Holding role grants every permission of the permission group.
create table marlin_role_permission_groups (
    role varchar(200) not null,
    group_name varchar(200) not null,
    primary key (role, group_name)
);
