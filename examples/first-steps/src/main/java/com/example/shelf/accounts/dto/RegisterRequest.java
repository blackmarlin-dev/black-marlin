package com.example.shelf.accounts.dto;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;

/** Accounts checks the email and the password length, so both errors come back together. */
public record RegisterRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 256) String password) {
}
