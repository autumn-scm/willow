package com.willow.application.usecase;

import java.util.Set;
import java.util.regex.Pattern;

/** Small helpers for building fix prompts. */
final class FixPrompts {

    /** Related (read-only) files are shown in shorter form than files that will be changed. */
    static final int RELATED_FILE_CHARS = 6_000;
    private static final Set<String> CODE_EXTENSIONS = Set.of(
            "java", "kt", "kts", "scala", "groovy", "py", "go", "rs", "ts", "tsx", "js", "jsx", "cs");

    private FixPrompts() {
    }

    /** The type a source file declares by convention: {@code src/Foo.java} gives {@code Foo}; null for other files. */
    static String typeName(String path) {
        String file = path.substring(path.lastIndexOf('/') + 1);
        int dot = file.lastIndexOf('.');
        if (dot <= 0 || !CODE_EXTENSIONS.contains(file.substring(dot + 1).toLowerCase(java.util.Locale.ROOT))) {
            return null;
        }
        String name = file.substring(0, dot);
        return name.matches("[A-Z][A-Za-z0-9_]*[a-z][A-Za-z0-9_]*") ? name : null;
    }

    /** True if {@code text} uses {@code typeName} as a whole word. */
    static boolean mentions(String text, String typeName) {
        return Pattern.compile("\\b" + Pattern.quote(typeName) + "\\b").matcher(text).find();
    }

    /** Cuts text to {@code maxChars} for a prompt and says so; the stored file is never changed. */
    static String clip(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "\n[... file continues; " + (text.length() - maxChars)
                + " more characters not shown ...]";
    }
}
