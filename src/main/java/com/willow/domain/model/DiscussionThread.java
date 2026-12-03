package com.willow.domain.model;

/**
 * Represents a comment or review thread on a merge request.
 */
public record DiscussionThread(
        String discussionId,
        String noteId,
        String authorUsername,
        String body,
        String filePath,
        Integer newLine,
        boolean resolved
) {
}
