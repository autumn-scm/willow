package com.willow.domain.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public class DeterministicLogParser {

    private static final int MAX_SUMMARY_LENGTH = 3_999;
    private static final Pattern COMPILATION_ERROR = Pattern.compile(
            "(?i)(?:\\[ERROR\\].*\\.\\w+:\\[\\d+[,)]|\\berror:|\\be: file:|compilation error|compilation failure|compile(?:java|kotlin)? failed|\\[ERROR\\].*maven-compiler-plugin)");
    private static final Pattern TEST_FAILURE = Pattern.compile(
            "(?i)(?:tests? run:.*(?:failures?:\\s*[1-9]|errors?:\\s*[1-9])|"
                    + "there (?:were|was) failing tests?|assertionfailederror|assertionerror|"
                    + "comparisonfailure|expected:.*but was:|test failed|tests failed)");
    private static final Pattern EXIT_CODE = Pattern.compile(
            "(?i)(?:exit code|exited with|process finished with|finished with non-zero exit)");
    private static final Pattern TEST_TRACE_CONTINUATION = Pattern.compile(
            "^\\s*(?:at\\s+|Caused by:|Suppressed:|\\.\\.\\. \\d+ more|Expected:|Actual:|but was:|"
                    + "org\\.opentest4j\\.|java\\.lang\\.)");

    public Result parse(String rawLog) {
        if (rawLog == null || rawLog.isBlank()) {
            return new Result(FailureCategory.NONE, "No failed job log content was available.");
        }

        List<String> lines = rawLog.lines().toList();
        Set<String> selected = new LinkedHashSet<>();
        boolean compilation = false;
        boolean tests = false;
        boolean captureTestTrace = false;
        for (String line : lines) {
            String trimmed = line.strip();
            if (COMPILATION_ERROR.matcher(trimmed).find()) {
                compilation = true;
                captureTestTrace = false;
                addLine(selected, trimmed);
            } else if (TEST_FAILURE.matcher(trimmed).find()) {
                tests = true;
                captureTestTrace = true;
                addLine(selected, trimmed);
            } else if (EXIT_CODE.matcher(trimmed).find()) {
                addLine(selected, trimmed);
            } else if (captureTestTrace && TEST_TRACE_CONTINUATION.matcher(trimmed).find()) {
                addLine(selected, trimmed);
            } else if (trimmed.isEmpty()) {
                captureTestTrace = false;
            }
        }

        FailureCategory category = compilation ? FailureCategory.COMPILATION_ERROR
                : tests ? FailureCategory.TEST_FAILURE : FailureCategory.OTHER_FAILURE;
        if (selected.isEmpty()) {
            selected.add("The failed job did not contain a recognized compilation or test failure signature.");
        }
        StringBuilder summary = new StringBuilder("Failure category: ").append(category);
        for (String line : selected) {
            if (summary.length() + line.length() + 1 >= MAX_SUMMARY_LENGTH) {
                int remaining = MAX_SUMMARY_LENGTH - summary.length() - 2;
                if (remaining > 0) {
                    summary.append('\n').append(line, 0, Math.min(remaining, line.length()));
                }
                break;
            }
            summary.append('\n').append(line);
        }
        return new Result(category, summary.toString());
    }

    private static void addLine(Set<String> selected, String line) {
        if (!line.isBlank()) {
            selected.add(line);
        }
    }

    public enum FailureCategory {
        COMPILATION_ERROR,
        TEST_FAILURE,
        OTHER_FAILURE,
        NONE
    }

    public record Result(FailureCategory category, String summary) {}
}
