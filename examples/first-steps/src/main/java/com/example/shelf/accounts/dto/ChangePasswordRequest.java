package com.example.shelf.accounts.dto;

import dev.blackmarlin.validation.NotBlank;

public record ChangePasswordRequest(@NotBlank String currentPassword, @NotBlank String newPassword) {
}
