-- Events of marlin-kafka's DatabaseOutbox, written in the transaction that published them. One
-- instance at a time relays them to Kafka in id order and deletes each once Kafka has it; rows
-- Kafka won't take are parked (parked_at) with the error.
create table marlin_outbox (
    id        bigserial                primary key,
    topic     text                     not null,
    key       text,
    headers   text                     not null,
    payload   bytea                    not null,
    added_at  timestamp with time zone not null,
    attempts  integer                  not null default 0,
    error     text,
    parked_at timestamp with time zone
);

create index marlin_outbox_parked on marlin_outbox (parked_at) where parked_at is not null;
