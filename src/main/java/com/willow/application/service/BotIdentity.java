package com.willow.application.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Objects;

@Component
public final class BotIdentity {

    private final String name;
    private final String slug;

    public BotIdentity(
            @Value("${willow.identity.name}") String name) {
        this.name = requireName(name);
        this.slug = slugify(this.name);
    }

    public String name() {
        return name;
    }

    public String slug() {
        return slug;
    }

    public String label(String suffix) {
        return slug + "::" + requireSuffix(suffix);
    }

    public String branch(String path) {
        return slug + "/" + requireSuffix(path);
    }

    public String marker(String name) {
        return "<!-- " + slug + "-" + requireSuffix(name) + " -->";
    }

    private static String requireName(String value) {
        Objects.requireNonNull(value, "bot identity name must not be null");
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Bot identity name must not be blank");
        }
        slugify(normalized);
        return normalized;
    }

    private static String slugify(String value) {
        String slug = value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-|-$", "");
        if (slug.isEmpty()) {
            throw new IllegalArgumentException("Bot identity must contain an ASCII letter or digit");
        }
        return slug;
    }

    private static String requireSuffix(String suffix) {
        Objects.requireNonNull(suffix, "identity suffix must not be null");
        String normalized = suffix.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || !normalized.matches("[a-z0-9][a-z0-9/-]*")) {
            throw new IllegalArgumentException("Identity suffix must contain only lowercase letters, digits, '/' or '-'");
        }
        return normalized;
    }
}
