package com.example.shelf.bookmarks.dto;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Pattern;
import dev.blackmarlin.validation.Size;

/** Checked before the controller runs; a bad request gets a 400 listing every invalid field. */
public record UpdateBookmarkRequest(
    @NotBlank
    @Size(max = 2000)
    @Pattern(regexp = "https?://\\S+", message = "must start with http:// or https://")
    String url,
    @NotBlank @Size(max = 200) String title,
    @Size(max = 2000) String note) {
}
