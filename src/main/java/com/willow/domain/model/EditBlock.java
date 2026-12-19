package com.willow.domain.model;

/**
 * One edit to an existing file.
 *
 * <p>A {@code REPLACE} edit swaps {@code search}, which must match the current text exactly once, for
 * {@code replace}. An insert edit keeps the file as it is and adds {@code replace} on the line after
 * ({@code INSERT_AFTER}) or before ({@code INSERT_BEFORE}) the line or lines of {@code search}, the anchor, which
 * must also match exactly once. An anchor of one line is far easier to copy correctly than a long search.
 * An {@code AT_END} edit needs no anchor: it adds {@code replace} at the end of the file's body, before the
 * file's last closing brace (the end of a Java class), so a new method or test needs no line copied at all.
 */
public record EditBlock(String search, String replace, Placement placement) {

    public enum Placement { REPLACE, INSERT_AFTER, INSERT_BEFORE, AT_END }

    public EditBlock {
        if (placement == Placement.AT_END) {
            search = search == null ? "" : search;
        } else if (search == null || search.isEmpty()) {
            throw new IllegalArgumentException("An edit must have non-empty search text");
        }
        replace = replace == null ? "" : replace;
        placement = placement == null ? Placement.REPLACE : placement;
        if (placement != Placement.REPLACE && replace.isBlank()) {
            throw new IllegalArgumentException("An insert must have text to insert");
        }
    }

    public EditBlock(String search, String replace) {
        this(search, replace, Placement.REPLACE);
    }

    public static EditBlock insertAfter(String anchor, String text) {
        return new EditBlock(anchor, text, Placement.INSERT_AFTER);
    }

    public static EditBlock insertBefore(String anchor, String text) {
        return new EditBlock(anchor, text, Placement.INSERT_BEFORE);
    }

    public static EditBlock insertAtEnd(String text) {
        return new EditBlock("", text, Placement.AT_END);
    }
}
