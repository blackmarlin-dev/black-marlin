package com.example.shelf.accounts.dto;

import java.time.Instant;

/** The session's CSRF token; the cookie itself is HttpOnly, out of JavaScript's reach. */
public record SessionView(String csrfToken, Instant expiresAt) {
}
