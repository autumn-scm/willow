package com.willow.domain.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GlobAndParserRegressionTest {

    @Test
    void globsMatchNestedFiles() {
        assertThat(RiskScorer.matchesAny(List.of("**/*.md"), "docs/a.md")).isTrue();
        assertThat(RiskScorer.matchesAny(List.of("**/*.md"), "README.md")).isTrue();
        assertThat(RiskScorer.matchesAny(List.of("**/*.min.js"), "src/x/a.min.js")).isTrue();
        assertThat(RiskScorer.matchesAny(List.of("package-lock.json"), "web/package-lock.json")).isTrue();
        assertThat(RiskScorer.matchesAny(List.of("pom.xml"), "sub/pom.xml")).isTrue();
        assertThat(RiskScorer.matchesAny(List.of("docs/**"), "docs/a/b.txt")).isTrue();
        assertThat(RiskScorer.matchesAny(List.of("**/db/migration/**"), "src/main/resources/db/migration/V1.sql"))
                .isTrue();
        assertThat(RiskScorer.matchesAny(List.of("**/*.md"), "src/Main.java")).isFalse();
        assertThat(RiskScorer.matchesAny(List.of("docs/**"), "mydocs/a.txt")).isFalse();
    }

    @Test
    void testFailureIsNotMistakenForCompilationError() {
        String log = "[INFO] --- maven-compiler-plugin:3.13.0:testCompile (default-testCompile) @ app ---\n"
                + "[ERROR] Tests run: 3, Failures: 1, Errors: 0, Skipped: 0\n";
        assertThat(new DeterministicLogParser().parse(log).category())
                .isEqualTo(DeterministicLogParser.FailureCategory.TEST_FAILURE);
    }
}
