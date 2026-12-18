package com.willow.application.usecase;

import java.util.List;

/** Checks on repository paths that come from model output. */
final class RepositoryPaths {

    private RepositoryPaths() {
    }

    /** True for blank, absolute, drive-letter, control-character, or {@code .}/{@code ..} paths. */
    static boolean isUnsafe(String path) {
        String normalized = path.replace('\\', '/');
        List<String> segments = List.of(normalized.split("/"));
        return normalized.isBlank() || normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")
                || normalized.chars().anyMatch(Character::isISOControl)
                || segments.stream().anyMatch(segment -> segment.isBlank() || segment.equals(".")
                || segment.equals(".."));
    }
}
