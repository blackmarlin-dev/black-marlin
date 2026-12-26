package com.example.shelf.accounts.dto;

import dev.blackmarlin.accounts.Account;
import java.time.Instant;
import java.util.Set;

/** What callers see of an account: never the password hash. */
public record AccountView(String id, String email, Set<String> roles, Instant createdAt) {

    public static AccountView of(Account account) {
        return new AccountView(account.id(), account.email(), account.roles(), account.createdAt());
    }
}
