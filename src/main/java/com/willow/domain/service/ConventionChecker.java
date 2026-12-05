package com.willow.domain.service;

import com.willow.domain.model.DiffFile;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ConventionChecker {

    public record Violation(String filePath, int newLine, String pattern, String reason) {}
    public record ForbiddenImport(String pattern, String reason) {}

    public List<Violation> findViolations(List<DiffFile> diffs,
                                          List<ForbiddenImport> forbiddenImports) {
        List<Violation> violations = new ArrayList<>();
        if (diffs == null || forbiddenImports == null) {
            return violations;
        }
        for (DiffFile diff : diffs) {
            String filePath = diff.newPath() != null && !diff.newPath().isBlank()
                    ? diff.newPath() : diff.oldPath();
            if (filePath == null) {
                continue;
            }
            List<AddedLine> addedLines = parseAddedLines(diff.unifiedDiff());
            for (AddedLine addedLine : addedLines) {
                for (ForbiddenImport forbidden : forbiddenImports) {
                    if (forbidden.pattern() != null && !forbidden.pattern().isBlank()
                            && addedLine.text().contains(forbidden.pattern())) {
                        violations.add(new Violation(filePath, addedLine.line(), forbidden.pattern(),
                                forbidden.reason()));
                    }
                }
            }
        }
        return List.copyOf(violations);
    }

    public List<Violation> findForbiddenImports(List<DiffFile> diffs,
                                                 List<ForbiddenImport> forbiddenImports) {
        return findViolations(diffs, forbiddenImports);
    }

    public boolean containsAddedLine(List<DiffFile> diffs, String filePath, int newLine) {
        if (diffs == null || filePath == null || filePath.isBlank() || newLine < 1) {
            return false;
        }
        return diffs.stream().anyMatch(diff -> {
            String changedPath = diff.newPath() != null && !diff.newPath().isBlank()
                    ? diff.newPath() : diff.oldPath();
            return filePath.equals(changedPath)
                    && parseAddedLines(diff.unifiedDiff()).stream()
                    .anyMatch(addedLine -> addedLine.line() == newLine);
        });
    }

    private static List<AddedLine> parseAddedLines(String unifiedDiff) {
        if (unifiedDiff == null || unifiedDiff.isBlank()) {
            return List.of();
        }
        List<AddedLine> result = new ArrayList<>();
        int currentLine = -1;
        for (String line : unifiedDiff.split("\\r?\\n", -1)) {
            Matcher hunkMatcher = Pattern.compile("^@@[^@]*\\+(\\d+)(?:,\\d+)?[^@]*@@.*$")
                    .matcher(line);
            if (hunkMatcher.matches()) {
                currentLine = Integer.parseInt(hunkMatcher.group(1));
            } else if (line.startsWith("+") && !line.startsWith("+++") && currentLine > 0) {
                result.add(new AddedLine(currentLine, line.substring(1)));
                currentLine++;
            } else if (line.startsWith("-") && !line.startsWith("---")) {
                // Deleted lines do not advance the new-file line number.
            } else if (currentLine > 0 && line.startsWith(" ")) {
                currentLine++;
            }
        }
        return result;
    }

    private record AddedLine(int line, String text) {}
}
