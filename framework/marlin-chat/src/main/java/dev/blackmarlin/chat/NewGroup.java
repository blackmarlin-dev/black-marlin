package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;
import java.util.List;

/**
 * A group to create. The caller becomes its owner.
 *
 * @param title up to 200 characters
 * @param members the other accounts to add as members
 */
public record NewGroup(@NotBlank @Size(max = 200) String title, List<String> members) {
}
