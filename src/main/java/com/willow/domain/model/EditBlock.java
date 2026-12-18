package com.willow.domain.model;

/**
 * One search/replace edit to an existing file. {@code search} must match the current text exactly once.
 */
public record EditBlock(String search, String replace) {

    public EditBlock {
        if (search == null || search.isEmpty()) {
            throw new IllegalArgumentException("An edit must have non-empty search text");
        }
        replace = replace == null ? "" : replace;
    }
}
