package com.example.hello.users;

import dev.blackmarlin.validation.Email;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.NotNull;
import dev.blackmarlin.validation.Size;

/** Checked by the generated CreateUserRequest_Validator before the controller runs. */
public record CreateUserRequest(
    @NotBlank @Size(max = 100) String name,
    @NotNull @Email String email) {
}
