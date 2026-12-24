-- Webhooks the app sends, for marlin-webhooks (ADR 0060): the endpoints subscribers added, and
-- each delivery of an event to one of them.

create table marlin_webhook_endpoints (
    id varchar(36) primary key,
    -- The tenant that added the endpoint, or '' in an app without tenancy.
    tenant varchar(255) not null default '',
    url varchar(2000) not null,
    -- Event names separated by commas; order.* matches every order event and * every event.
    events varchar(2000) not null,
    description varchar(500) not null default '',
    -- The signing secret, AES-GCM ciphertext under marlin.encryption, never the plain value.
    secret bytea not null,
    -- After a rotation, the old secret also signs until previous_secret_until.
    previous_secret bytea,
    previous_secret_until timestamp with time zone,
    enabled boolean not null,
    -- Why the endpoint was turned off, such as repeated failures; null while enabled.
    disabled_reason varchar(500),
    -- Deliveries in a row that failed every attempt; a success sets it back to 0.
    failures integer not null default 0,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null
);

create index marlin_webhook_endpoints_tenant on marlin_webhook_endpoints (tenant);

create table marlin_webhook_deliveries (
    -- Sent as the webhook-id header, so receivers can spot a repeat.
    id varchar(40) primary key,
    endpoint_id varchar(36) not null references marlin_webhook_endpoints (id) on delete cascade,
    tenant varchar(255) not null default '',
    event varchar(200) not null,
    -- The JSON body sent: {"type": ..., "timestamp": ..., "data": ...}.
    payload text not null,
    -- pending, succeeded or failed.
    status varchar(20) not null,
    attempts integer not null default 0,
    -- The last attempt's response status and the start of its body, or why it couldn't be sent.
    response_status integer,
    response_body varchar(1000),
    error varchar(1000),
    created_at timestamp with time zone not null,
    last_attempt_at timestamp with time zone
);

create index marlin_webhook_deliveries_endpoint on marlin_webhook_deliveries (endpoint_id, created_at);
create index marlin_webhook_deliveries_created on marlin_webhook_deliveries (created_at);
