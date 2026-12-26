package com.example.shelf.accounts.dto;

import dev.blackmarlin.validation.NotBlank;

public record SignInRequest(@NotBlank String email, @NotBlank String password) {
}
