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

    public static boolean matchesAny(List<String> patterns, String path) {
        String normalizedPath = "/" + path.replace('\\', '/').replaceAll("^/+", "");
        String normalized = path.replace('\\', '/').replaceAll("^/+", "");
        for (String rawPattern : patterns) {
            if (rawPattern == null || rawPattern.isBlank()) {
                continue;
            }
            String pattern = rawPattern.trim().replace('\\', '/').replaceAll("^/+", "");
            if (matchesPattern(pattern, normalized, normalizedPath)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesPattern(String pattern, String path, String slashPath) {
        if (pattern.equals(path)) {
            return true;
        }
        if (pattern.startsWith("**/")) {
            String suffix = pattern.substring(3);
            if (matchesPattern(suffix, path, slashPath)) {
                return true;
            }
            if (suffix.contains("/")) {
                return slashPath.matches(toRegex(pattern));
            }
            return path.equals(suffix) || path.endsWith("/" + suffix)
                    || (!suffix.contains("*") && path.contains("/" + suffix + "/"));
        }
        if (pattern.endsWith("/**")) {
            String prefix = pattern.substring(0, pattern.length() - 3);
            return path.equals(prefix) || path.startsWith(prefix + "/");
        }
        if (pattern.contains("*")) {
            return path.matches(toRegex(pattern));
        }
        return path.startsWith(pattern + "/");
    }

    private static String toRegex(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char character = pattern.charAt(i);
            if (character == '*') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
                    regex.append(".*");
                    i++;
                } else {
                    regex.append("[^/]*");
                }
            } else if (".[](){}+$^|".indexOf(character) >= 0) {
                regex.append('\\').append(character);
            } else {
                regex.append(character);
            }
        }
        return regex.toString();
    }
}
