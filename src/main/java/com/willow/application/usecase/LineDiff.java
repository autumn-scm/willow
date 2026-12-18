package com.willow.application.usecase;

import java.util.ArrayList;
import java.util.List;

/** A compact line diff, so a model can see what a change did without reading the whole file twice. */
final class LineDiff {

    /** Above this many line pairs (after common lines at both ends are set aside) no diff is computed. */
    private static final long MAX_CELLS = 4_000_000L;

    private LineDiff() {
    }

    /**
     * Changed lines marked {@code -} and {@code +}, with {@code context} unchanged lines around them and an
     * {@code @@ line N @@} header (N counts lines of the new text) per hunk; {@code null} when the texts are too
     * large to compare.
     */
    static String unified(String before, String after, int context) {
        String[] a = lines(before);
        String[] b = lines(after);
        int prefix = 0;
        while (prefix < a.length && prefix < b.length && a[prefix].equals(b[prefix])) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < a.length - prefix && suffix < b.length - prefix
                && a[a.length - 1 - suffix].equals(b[b.length - 1 - suffix])) {
            suffix++;
        }
        int n = a.length - prefix - suffix;
        int m = b.length - prefix - suffix;
        if ((long) (n + 1) * (m + 1) > MAX_CELLS) {
            return null;
        }
        // Longest common subsequence of the middle part, then a walk that emits the edit script.
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = a[prefix + i].equals(b[prefix + j])
                        ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        List<Line> script = new ArrayList<>();
        for (int k = 0; k < prefix; k++) {
            script.add(new Line(' ', a[k], k + 1));
        }
        int i = 0;
        int j = 0;
        while (i < n || j < m) {
            if (i < n && j < m && a[prefix + i].equals(b[prefix + j])) {
                script.add(new Line(' ', a[prefix + i], prefix + j + 1));
                i++;
                j++;
            } else if (i < n && (j == m || lcs[i + 1][j] >= lcs[i][j + 1])) {
                script.add(new Line('-', a[prefix + i], prefix + j + 1));
                i++;
            } else {
                script.add(new Line('+', b[prefix + j], prefix + j + 1));
                j++;
            }
        }
        for (int k = 0; k < suffix; k++) {
            script.add(new Line(' ', a[a.length - suffix + k], b.length - suffix + k + 1));
        }
        return render(script, context);
    }

    private static String render(List<Line> script, int context) {
        boolean[] keep = new boolean[script.size()];
        for (int k = 0; k < script.size(); k++) {
            if (script.get(k).op() != ' ') {
                for (int c = Math.max(0, k - context); c <= Math.min(script.size() - 1, k + context); c++) {
                    keep[c] = true;
                }
            }
        }
        StringBuilder out = new StringBuilder();
        boolean inHunk = false;
        for (int k = 0; k < script.size(); k++) {
            if (!keep[k]) {
                inHunk = false;
                continue;
            }
            Line line = script.get(k);
            if (!inHunk) {
                out.append("@@ line ").append(line.newLine()).append(" @@\n");
                inHunk = true;
            }
            out.append(line.op()).append(line.text()).append('\n');
        }
        return out.toString();
    }

    private static String[] lines(String text) {
        return text.replace("\r\n", "\n").split("\n", -1);
    }

    private record Line(char op, String text, int newLine) {}
}
