-- One-time codes for marlin-otp (OneTimeCodes with DatabaseOneTimeCodeStore): one live code per
-- purpose and subject, as a salted hash. Codes sent by email or SMS, sign-in exchange codes and
-- your own codes all use it.
create table if not exists marlin_one_time_codes (
    purpose varchar(100) not null,
    subject varchar(200) not null,
    hash varchar(120) not null,
    issued_at timestamp with time zone not null,
    expires_at timestamp with time zone not null,
    attempts integer not null default 0,
    primary key (purpose, subject)
);
