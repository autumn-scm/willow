package com.willow.application.usecase;

/** Recovers the JSON object from a model answer that wraps it in a Markdown fence or a sentence. */
final class ModelJson {

    private ModelJson() {
    }

    /** The text from the first '{' to the last '}', or the stripped answer itself if it has no such pair. */
    static String object(String content) {
        String text = content.strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        return start >= 0 && end > start ? text.substring(start, end + 1) : text;
    }
}
