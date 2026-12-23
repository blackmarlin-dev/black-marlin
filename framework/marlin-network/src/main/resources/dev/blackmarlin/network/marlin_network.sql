-- The networks each account's requests come from, for marlin-network (ADR 0059): one row per
-- account, device and IP address, so the table grows with new places, not with traffic.

create table marlin_network_sightings (
    id varchar(36) primary key,
    -- The signed-in caller's subject: an account id, or a token's sub.
    account_id varchar(255) not null,
    -- The marlin-devices device, or '' when the request came from no known device.
    device_id varchar(36) not null default '',
    ip varchar(45) not null,
    ip_version smallint not null,
    -- Looked up in the IP database files when the row was last written.
    asn bigint,
    isp varchar(200),
    country varchar(2),
    region varchar(100),
    city varchar(100),
    -- Null when unknown.
    tor boolean,
    vpn boolean,
    proxy boolean,
    hosting boolean,
    first_seen_at timestamp with time zone not null,
    last_seen_at timestamp with time zone not null,
    -- Requests counted at most once per marlin.network.touch-every.
    seen_count integer not null,
    unique (account_id, device_id, ip)
);

create index marlin_network_sightings_account_ip on marlin_network_sightings (account_id, ip);
create index marlin_network_sightings_last_seen on marlin_network_sightings (last_seen_at);
