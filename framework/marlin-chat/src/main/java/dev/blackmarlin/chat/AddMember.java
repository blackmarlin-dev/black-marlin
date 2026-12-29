package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;

/**
 * An account to add to a group.
 *
 * @param account the account
 * @param role {@code MEMBER} when null; only the owner adds an {@code ADMIN}
 */
public record AddMember(@NotBlank String account, Conversation.Role role) {
}
