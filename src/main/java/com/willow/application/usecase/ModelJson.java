package com.willow.application.usecase;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Reads the JSON object a model answers with. Models often wrap it in a Markdown fence or a sentence, leave a
 * raw line break inside a string (code!) or end a list with a comma, so those are accepted; anything else is
 * reported with the position and the kind of error, so the retry can tell the model what was wrong.
 */
final class ModelJson {

    private static final int MAX_DETAIL_CHARS = 200;

    private ModelJson() {
    }

    /** The text from the first '{' to the last '}', or the stripped answer itself if it has no such pair. */
    static String object(String content) {
        String text = content.strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        return start >= 0 && end > start ? text.substring(start, end + 1) : text;
    }

    static JsonNode parse(ObjectMapper objectMapper, String content) throws JsonProcessingException {
        return objectMapper.reader()
                .withFeatures(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS,
                        JsonReadFeature.ALLOW_TRAILING_COMMA,
                        JsonReadFeature.ALLOW_JAVA_COMMENTS,
                        JsonReadFeature.ALLOW_BACKSLASH_ESCAPING_ANY_CHARACTER)
                .readTree(object(content));
    }

    /** "line 12, column 40: Unexpected character ..." without any of the answer's text beyond what Jackson names. */
    static String describe(JsonProcessingException exception) {
        String message = exception.getOriginalMessage();
        message = message == null ? "" : message.lines().findFirst().orElse("").strip();
        if (message.length() > MAX_DETAIL_CHARS) {
            message = message.substring(0, MAX_DETAIL_CHARS);
        }
        JsonLocation location = exception.getLocation();
        String where = location == null || location.getLineNr() < 0 ? ""
                : "line " + location.getLineNr() + ", column " + location.getColumnNr() + ": ";
        return where + message;
    }
}
