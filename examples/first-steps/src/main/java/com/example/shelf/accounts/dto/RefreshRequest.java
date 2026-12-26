package com.example.shelf.accounts.dto;

import dev.blackmarlin.validation.NotBlank;

public record RefreshRequest(@NotBlank String refreshToken) {
}
