package com.willow.adapter.config;

public final class ConfigurationValueNormalizer {

    private ConfigurationValueNormalizer() {}

    public static String unquote(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.length() >= 2) {
            char first = normalized.charAt(0);
            char last = normalized.charAt(normalized.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return normalized.substring(1, normalized.length() - 1).trim();
            }
        }
        return normalized;
    }
}
