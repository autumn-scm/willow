package com.willow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

@SpringBootApplication
public class WillowApplication {

    public static void main(String[] args) {
        ensureSqliteParentDirectoryExists();
        SpringApplication.run(WillowApplication.class, args);
    }

    private static void ensureSqliteParentDirectoryExists() {
        String dbPath = System.getenv("WILLOW_DB_PATH");
        if (dbPath == null || dbPath.isBlank()) {
            dbPath = "./data/willow.db";
        }
        Path parent = Path.of(dbPath).toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to create SQLite database directory: " + parent, e);
            }
        }
    }
}
