package com.willow.domain.service;

import com.willow.domain.model.EditBlock;
import com.willow.domain.model.ModelOutputRejectedException;

import java.util.ArrayList;
import java.util.List;

/**
 * Applies search/replace edit blocks to a file's current text. Pure Java, no model involved.
 * Edits apply in order; each {@code search} must occur exactly once in the text as it stands after the
 * previous edits, so a wrong or ambiguous edit is rejected rather than guessed at.
 *
 * <p>The search text is matched exactly first. If that finds nothing, it is matched line by line ignoring
 * indentation and trailing whitespace, which is the usual way a model's copy of the text differs. A match this
 * way must still be unique, and the replacement is re-indented to where the text really is. If nothing
 * matches, the error names the first line of the search that differs from the file.
 */
public final class EditBlockApplier {

    /** Message of the exception raised when edits leave the text as it was. */
    public static final String NO_CHANGE_MESSAGE = "The edits do not change the file";
    private static final int PREVIEW_LENGTH = 80;
    private static final int MAX_EXCERPT_LINES = 12;
    private static final int EXCERPT_LINES_AFTER = 4;
    private static final int EXCERPT_LINE_LENGTH = 160;
    private static final int MAX_AMBIGUOUS_PLACES = 6;

    private EditBlockApplier() {
    }

    public static String apply(String original, List<EditBlock> edits) {
        if (original == null) {
            throw new EditApplyException("There is no current file content to apply edits to");
        }
        if (edits == null || edits.isEmpty()) {
            throw new EditApplyException("At least one edit is required");
        }
        boolean crlf = original.contains("\r\n");
        String text = original;
        int number = 0;
        for (EditBlock edit : edits) {
            number++;
            if (edit.placement() == EditBlock.Placement.AT_END) {
                text = insertAtEnd(text, edit, number, crlf);
                continue;
            }
            if (edit.placement() != EditBlock.Placement.REPLACE) {
                text = insertNextToAnchor(text, edit, number, crlf);
                continue;
            }
            String search = crlf ? toCrlf(edit.search()) : edit.search();
            String replace = crlf ? toCrlf(edit.replace()) : edit.replace();
            int first = text.indexOf(search);
            if (first < 0) {
                text = applyIgnoringIndentation(text, edit, number, crlf);
            } else if (text.indexOf(search, first + 1) >= 0) {
                throw ambiguous(number, edit.search(), Lines.of(text), exactMatchLines(text, search));
            } else {
                text = text.substring(0, first) + replace + text.substring(first + search.length());
            }
        }
        if (text.equals(original)) {
            throw new NoChangeException();
        }
        return text;
    }

    private static String applyIgnoringIndentation(String text, EditBlock edit, int number, boolean crlf) {
        Lines file = Lines.of(text);
        List<String> wanted = searchLines(edit.search());
        if (wanted.isEmpty() || wanted.stream().allMatch(line -> line.strip().isEmpty())) {
            throw notFound(number, edit.search());
        }
        List<Integer> matches = matchingStarts(file, wanted);
        if (matches.size() > 1) {
            throw ambiguous(number, edit.search(), file, matches);
        }
        if (matches.isEmpty()) {
            throw new EditApplyException(divergence(number, edit.search(), file, wanted, "search text"));
        }
        int start = matches.getFirst();
        int last = start + wanted.size() - 1;
        String replacement = reindent(edit.replace(), indentation(wanted.getFirst()), indentation(file.line(start)));
        if (edit.search().endsWith("\n") && replacement.endsWith("\n")) {
            replacement = replacement.substring(0, replacement.length() - (replacement.endsWith("\r\n") ? 2 : 1));
        }
        if (crlf) {
            replacement = toCrlf(replacement);
        }
        return text.substring(0, file.start(start)) + replacement + text.substring(file.end(last));
    }

    /** Lines at which all of {@code wanted} follow one another, ignoring indentation and trailing whitespace. */
    private static List<Integer> matchingStarts(Lines file, List<String> wanted) {
        List<Integer> matches = new ArrayList<>();
        for (int start = 0; start + wanted.size() <= file.count(); start++) {
            boolean same = true;
            for (int offset = 0; offset < wanted.size() && same; offset++) {
                same = file.line(start + offset).strip().equals(wanted.get(offset).strip());
            }
            if (same) {
                matches.add(start);
            }
        }
        return matches;
    }

    /** The line index at which each exact occurrence of {@code search} starts. */
    private static List<Integer> exactMatchLines(String text, String search) {
        List<Integer> lines = new ArrayList<>();
        for (int at = text.indexOf(search); at >= 0; at = text.indexOf(search, at + 1)) {
            int line = 0;
            for (int index = 0; index < at; index++) {
                if (text.charAt(index) == '\n') {
                    line++;
                }
            }
            lines.add(line);
        }
        return lines;
    }

    /** Adds the edit's text on the line after or before its anchor, which must match exactly one place. */
    private static String insertNextToAnchor(String text, EditBlock edit, int number, boolean crlf) {
        Lines file = Lines.of(text);
        List<String> wanted = searchLines(edit.search());
        if (wanted.isEmpty() || wanted.stream().allMatch(line -> line.strip().isEmpty())) {
            throw notFound(number, edit.search());
        }
        List<Integer> matches = matchingStarts(file, wanted);
        if (matches.size() > 1) {
            throw ambiguous(number, edit.search(), file, matches);
        }
        if (matches.isEmpty()) {
            throw new EditApplyException(divergence(number, edit.search(), file, wanted, "anchor"));
        }
        int start = matches.getFirst();
        int last = start + wanted.size() - 1;
        String inserted = edit.replace().replace("\r\n", "\n");
        // Text given without indentation takes the anchor's; text that already has some is taken as it is.
        String anchorIndent = indentation(file.line(start));
        String firstInserted = inserted.lines().filter(line -> !line.strip().isEmpty()).findFirst().orElse("");
        if (!anchorIndent.isEmpty() && indentation(firstInserted).isEmpty()) {
            inserted = reindent(inserted, "", anchorIndent);
        }
        while (inserted.endsWith("\n")) {
            inserted = inserted.substring(0, inserted.length() - 1);
        }
        String eol = crlf ? "\r\n" : "\n";
        if (crlf) {
            inserted = toCrlf(inserted);
        }
        return edit.placement() == EditBlock.Placement.INSERT_AFTER
                ? text.substring(0, file.end(last)) + eol + inserted + text.substring(file.end(last))
                : text.substring(0, file.start(start)) + inserted + eol + text.substring(file.start(start));
    }

    /**
     * Adds the edit's text before the file's last closing-brace line (the end of a Java class or similar), or at
     * the very end when the file does not end with one. Text given without indentation is indented like the
     * line above that brace, which is usually the end of the class's last member.
     */
    private static String insertAtEnd(String text, EditBlock edit, int number, boolean crlf) {
        Lines file = Lines.of(text);
        int last = file.count() - 1;
        while (last >= 0 && file.line(last).strip().isEmpty()) {
            last--;
        }
        String inserted = edit.replace().replace("\r\n", "\n");
        while (inserted.endsWith("\n")) {
            inserted = inserted.substring(0, inserted.length() - 1);
        }
        String eol = crlf ? "\r\n" : "\n";
        if (last < 0 || !file.line(last).strip().equals("}")) {
            String body = crlf ? toCrlf(inserted) : inserted;
            return text.isEmpty() || text.endsWith("\n") ? text + body + eol : text + eol + body + eol;
        }
        int above = last - 1;
        while (above >= 0 && file.line(above).strip().isEmpty()) {
            above--;
        }
        String memberIndent = above >= 0 ? indentation(file.line(above)) : "";
        if (memberIndent.isEmpty() && above >= 0 && file.line(above).strip().endsWith("{")) {
            memberIndent = "    "; // an empty class body
        }
        String firstInserted = inserted.lines().filter(line -> !line.strip().isEmpty()).findFirst().orElse("");
        if (!memberIndent.isEmpty() && indentation(firstInserted).isEmpty()) {
            inserted = reindent(inserted, "", memberIndent);
        }
        if (crlf) {
            inserted = toCrlf(inserted);
        }
        // A blank line separates the new member from the one above it, unless the class body is empty.
        String separator = above >= 0 && !file.line(above).strip().endsWith("{") ? eol : "";
        return text.substring(0, file.start(last)) + separator + inserted + eol + text.substring(file.start(last));
    }

    /** The search split into lines; a final line break does not add an empty line. */
    private static List<String> searchLines(String search) {
        List<String> lines = new ArrayList<>(List.of(search.split("\r?\n", -1)));
        if (search.endsWith("\n")) {
            lines.removeLast();
        }
        return lines;
    }

    /** Moves every line that starts with the search's indentation to the file's indentation. */
    private static String reindent(String replace, String searchIndent, String fileIndent) {
        if (searchIndent.equals(fileIndent)) {
            return replace;
        }
        String[] lines = replace.split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            if (!lines[index].strip().isEmpty() && lines[index].startsWith(searchIndent)) {
                lines[index] = fileIndent + lines[index].substring(searchIndent.length());
            }
        }
        return String.join("\n", lines);
    }

    private static String indentation(String line) {
        int end = 0;
        while (end < line.length() && (line.charAt(end) == ' ' || line.charAt(end) == '\t')) {
            end++;
        }
        return line.substring(0, end);
    }

    /** Names the first search line that differs from the file, at the place where the search matches furthest. */
    private static String divergence(int number, String search, Lines file, List<String> wanted, String what) {
        String firstWanted = wanted.getFirst().strip();
        int bestStart = -1;
        int bestLength = 0;
        for (int start = 0; start < file.count(); start++) {
            if (!file.line(start).strip().equals(firstWanted)) {
                continue;
            }
            int length = 1;
            while (length < wanted.size() && start + length < file.count()
                    && file.line(start + length).strip().equals(wanted.get(length).strip())) {
                length++;
            }
            if (length > bestLength) {
                bestLength = length;
                bestStart = start;
            }
        }
        if (bestStart < 0) {
            return notFound(number, search).getMessage();
        }
        int differing = bestStart + bestLength;
        String actual = differing < file.count() ? "\"" + preview(file.line(differing)) + "\"" : "the end of the file";
        StringBuilder excerpt = new StringBuilder();
        int shownEnd = Math.min(file.count(), Math.min(bestStart + MAX_EXCERPT_LINES, differing + EXCERPT_LINES_AFTER));
        for (int line = bestStart; line < shownEnd; line++) {
            excerpt.append('\n').append(preview(file.line(line), EXCERPT_LINE_LENGTH));
        }
        return "Edit " + number + ": the " + what + " was not found. Its first " + bestLength + " line(s) match the "
                + "file from line " + (bestStart + 1) + ", but " + (what.equals("anchor") ? "anchor" : "search")
                + " line " + (bestLength + 1) + " (\""
                + preview(wanted.get(bestLength)) + "\") differs from file line " + (differing + 1) + " ("
                + actual + "). Copy the text exactly from the current file. The file reads there:" + excerpt
                + "\n(end of excerpt)";
    }

    private static EditApplyException notFound(int number, String search) {
        return new EditApplyException("Edit " + number + ": the search text was not found in the file "
                + "(starts with \"" + preview(search) + "\"). Copy it exactly from the current file; to add new "
                + "code, use \"insertAfter\" with one line that exists in the file instead.");
    }

    /**
     * Names the places the search matches and the line after each, so a retry can pick a line that is unique (such
     * as a method signature) instead of guessing more context.
     */
    private static EditApplyException ambiguous(int number, String search, Lines file, List<Integer> matches) {
        StringBuilder places = new StringBuilder();
        int shown = 0;
        for (int start : matches) {
            if (shown++ == MAX_AMBIGUOUS_PLACES) {
                places.append("\n(").append(matches.size() - MAX_AMBIGUOUS_PLACES).append(" more)");
                break;
            }
            int next = start + searchLines(search).size();
            places.append("\n- line ").append(start + 1)
                    .append(next < file.count() ? ", followed by \"" + preview(file.line(next)) + "\"" : "");
        }
        return new EditApplyException("Edit " + number + ": the search text matches " + matches.size()
                + " places (starts with \"" + preview(search) + "\"):" + places
                + "\nUse a line that occurs only once, such as a method signature, or include more surrounding "
                + "lines. To add a new method or test at the end of the class, use {\"insertAtEnd\": true, "
                + "\"insert\": \"...\"} instead.");
    }

    private static String toCrlf(String value) {
        return value.replace("\r\n", "\n").replace("\n", "\r\n");
    }

    private static String preview(String value) {
        return preview(value, PREVIEW_LENGTH);
    }

    private static String preview(String value, int maxLength) {
        String firstLine = value.lines().findFirst().orElse("").stripTrailing();
        firstLine = maxLength == PREVIEW_LENGTH ? firstLine.strip() : firstLine;
        return firstLine.length() > maxLength ? firstLine.substring(0, maxLength) + "..." : firstLine;
    }

    /** A text cut into lines, remembering where each line starts and ends (without its line break). */
    private record Lines(String text, int[] starts, int[] ends) {

        static Lines of(String text) {
            List<int[]> bounds = new ArrayList<>();
            int start = 0;
            for (int index = 0; index < text.length(); index++) {
                if (text.charAt(index) == '\n') {
                    int end = index > start && text.charAt(index - 1) == '\r' ? index - 1 : index;
                    bounds.add(new int[] {start, end});
                    start = index + 1;
                }
            }
            if (start < text.length()) {
                bounds.add(new int[] {start, text.length()});
            }
            int[] starts = new int[bounds.size()];
            int[] ends = new int[bounds.size()];
            for (int index = 0; index < bounds.size(); index++) {
                starts[index] = bounds.get(index)[0];
                ends[index] = bounds.get(index)[1];
            }
            return new Lines(text, starts, ends);
        }

        int count() {
            return starts.length;
        }

        String line(int index) {
            return text.substring(starts[index], ends[index]);
        }

        int start(int index) {
            return starts[index];
        }

        int end(int index) {
            return ends[index];
        }
    }

    /** A model-proposed edit that cannot be applied safely. */
    public static class EditApplyException extends ModelOutputRejectedException {
        public EditApplyException(String message) {
            super(message);
        }
    }

    /** The edits are valid but leave the file as it was. */
    public static final class NoChangeException extends EditApplyException {
        public NoChangeException() {
            super(NO_CHANGE_MESSAGE);
        }
    }
}
