package {{pkg}};

import dev.blackmarlin.validation.NotBlank;

/** method is totp, email, sms or recovery, from the sign-in's methods. */
public record SecondFactorRequest(@NotBlank String challenge, @NotBlank String method, @NotBlank String code) {
}
