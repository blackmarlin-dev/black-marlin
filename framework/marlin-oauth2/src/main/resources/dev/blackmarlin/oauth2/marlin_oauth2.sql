-- marlin-oauth2: accounts' identities at providers such as Google or GitHub (ADR 0027).
-- An identity is linked to one account, and an account has at most one identity per provider.
create table marlin_external_identities (
    provider varchar(50) not null,
    -- The provider's id for the user: the ID token's sub, or GitHub's numeric user id.
    subject varchar(255) not null,
    account_id varchar(36) not null references marlin_accounts (id) on delete cascade,
    -- The verified email the provider gave when the identity was linked, for showing, or null.
    email varchar(254),
    linked_at timestamp with time zone not null,
    primary key (provider, subject),
    unique (account_id, provider)
);
