package com.willow.domain.service;

import com.willow.domain.model.DiffFile;
import com.willow.domain.model.RiskLevel;
import java.util.List;

public class RiskScorer {

    public RiskLevel score(List<String> highRiskPaths,
                           List<String> mediumRiskPaths,
                           int highRiskLineThreshold,
                           int mediumRiskLineThreshold,
                           List<DiffFile> diffs) {
        int changedLines = diffs == null ? 0 : diffs.stream()
                .mapToInt(diff -> Math.max(0, diff.additions()) + Math.max(0, diff.deletions()))
                .sum();

        boolean highPath = diffs != null && diffs.stream()
                .map(diff -> path(diff))
                .filter(path -> !path.isBlank())
                .anyMatch(path -> matchesAny(highRiskPaths, path));
        if (highPath || (highRiskLineThreshold > 0 && changedLines >= highRiskLineThreshold)) {
            return RiskLevel.HIGH;
        }

        boolean mediumPath = diffs != null && diffs.stream()
                .map(diff -> path(diff))
                .filter(path -> !path.isBlank())
                .anyMatch(path -> matchesAny(mediumRiskPaths, path));
        if (mediumPath || (mediumRiskLineThreshold > 0 && changedLines >= mediumRiskLineThreshold)) {
            return RiskLevel.MEDIUM;
        }
        return RiskLevel.LOW;
    }

    private static String path(DiffFile diff) {
        return diff.newPath() != null && !diff.newPath().isBlank()
                ? diff.newPath().replace('\\', '/')
                : diff.oldPath() == null ? "" : diff.oldPath().replace('\\', '/');
    }

    /**
     * Glob match over repository paths. {@code *} stays inside one path segment, {@code **} crosses segments,
     * {@code **}{@code /} also matches no directory at all, a trailing {@code /**} matches a directory and
     * everything below it, and a plain directory name matches that directory at the repository root. A pattern
     * without a slash (such as {@code pom.xml} or {@code *.md}) matches the file name at any depth.
     */
    public static boolean matchesAny(List<String> patterns, String path) {
        String normalized = path.replace('\\', '/').replaceAll("^/+", "");
        for (String rawPattern : patterns) {
            if (rawPattern == null || rawPattern.isBlank()) {
                continue;
            }
            String pattern = rawPattern.trim().replace('\\', '/').replaceAll("^/+", "");
            if (matchesPattern(pattern, normalized)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesPattern(String pattern, String path) {
        if (pattern.equals(path)) {
            return true;
        }
        String regex = toRegex(pattern);
        if (path.matches(regex)) {
            return true;
        }
        if (!pattern.contains("/")) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (name.matches(regex)) {
                return true;
            }
        }
        // A plain directory pattern covers everything below it.
        return !pattern.endsWith("/**") && path.matches(regex + "/.*");
    }

    private static String toRegex(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char character = pattern.charAt(i);
            if (character == '*') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
                    boolean slashAfter = i + 2 < pattern.length() && pattern.charAt(i + 2) == '/';
                    boolean slashBefore = i > 0 && pattern.charAt(i - 1) == '/';
                    if (slashAfter) {
                        regex.append("(?:.*/)?");
                        i += 2;
                    } else if (slashBefore && i + 2 == pattern.length()) {
                        // "dir/**": the directory itself or anything below it
                        regex.setLength(regex.length() - 1);
                        regex.append("(?:/.*)?");
                        i++;
                    } else {
                        regex.append(".*");
                        i++;
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (character == '?') {
                regex.append("[^/]");
            } else if (".[](){}+$^|\\".indexOf(character) >= 0) {
                regex.append('\\').append(character);
            } else {
                regex.append(character);
            }
        }
        return regex.toString();
    }
}
