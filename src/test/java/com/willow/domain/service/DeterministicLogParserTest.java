package com.willow.domain.service;

import com.willow.domain.service.DeterministicLogParser.FailureCategory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DeterministicLogParserTest {

    private final DeterministicLogParser parser = new DeterministicLogParser();

    @Test
    void extractsCompilationDiagnosticsWithoutForwardingUnrelatedLogLines() {
        var result = parser.parse("unrelated credential-like output\n"
                + "[ERROR] src/main/java/App.java:[18,4] cannot find symbol\n"
                + "full raw build context");

        assertThat(result.category()).isEqualTo(FailureCategory.COMPILATION_ERROR);
        assertThat(result.summary()).contains("cannot find symbol")
                .doesNotContain("credential-like", "full raw build context");
        assertThat(result.summary().length()).isLessThan(4_000);
    }

    @Test
    void identifiesTestFailuresAndBoundsExtractedOutput() {
        var testFailure = parser.parse(
                "Tests run: 2, Failures: 1\norg.opentest4j.AssertionFailedError: expected true\n"
                        + "\tat example.Test.run(Test.java:12)");
        var oversized = parser.parse("[ERROR] src/App.java:[1,1] " + "x".repeat(10_000));

        assertThat(testFailure.category()).isEqualTo(FailureCategory.TEST_FAILURE);
        assertThat(testFailure.summary()).contains("AssertionFailedError", "Test.java:12");
        assertThat(oversized.summary().length()).isLessThan(4_000);
    }
}
