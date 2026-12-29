package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;

/**
 * A member's new role, which only the group's owner gives. {@code OWNER} hands the group over: the
 * old owner becomes an admin.
 *
 * @param role the new role
 */
public record ChangeRole(@NotNull Conversation.Role role) {
}
