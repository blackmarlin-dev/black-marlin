package com.example.hello.users;

import dev.blackmarlin.annotations.Config;
import dev.blackmarlin.annotations.Default;
import dev.blackmarlin.core.config.Live;
import dev.blackmarlin.validation.Min;
import java.util.List;

/**
 * Settings for users, read from the {@code users.*} keys. Startup fails if one is invalid, or if
 * {@code users.*} has a key this record doesn't read. {@code maxUsers} is {@link Live}: editing
 * {@code ./config/application.yml} changes it without a restart.
 *
 * @param maxUsers       how many users the service keeps; changes while the app runs
 * @param blockedDomains email domains that can't sign up
 */
@Config("users")
public record UsersConfig(@Default("1000") @Min(1) Live<Integer> maxUsers, List<String> blockedDomains) {
}
