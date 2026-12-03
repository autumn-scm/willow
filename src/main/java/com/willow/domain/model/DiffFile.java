package com.willow.domain.model;

/**
 * Represents a single changed file in a merge request diff.
 */
public record DiffFile(
        String oldPath,
        String newPath,
        boolean newFile,
        boolean deletedFile,
        boolean renamedFile,
        String unifiedDiff,
        int additions,
        int deletions
) {
}
