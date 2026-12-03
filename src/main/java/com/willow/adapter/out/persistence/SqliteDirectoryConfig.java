package com.willow.adapter.out.persistence;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Ensures the parent directory for a file-backed SQLite datasource exists
 * before HikariCP initializes the {@link javax.sql.DataSource}.
 */
@Configuration
public class SqliteDirectoryConfig implements BeanPostProcessor {

    private static final String SQLITE_PREFIX = "jdbc:sqlite:";

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof DataSourceProperties properties) {
            ensureSqliteDirectoryExists(properties.getUrl());
        }
        return bean;
    }

    static void ensureSqliteDirectoryExists(String url) {
        if (url == null || !url.startsWith(SQLITE_PREFIX)) {
            return;
        }
        String filePath = url.substring(SQLITE_PREFIX.length()).split("\\?")[0];
        if (filePath.isBlank() || ":memory:".equals(filePath)) {
            return;
        }
        Path parent = Path.of(filePath).toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to create SQLite directory: " + parent, e);
            }
        }
    }
}
