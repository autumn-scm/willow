package com.willow.application.usecase;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JavaSyntaxCheckerTest {

    @Test
    void acceptsValidJavaWithoutNeedingItsDependencies() {
        assertThat(JavaSyntaxChecker.problems("""
                package dev.example;

                import org.springframework.stereotype.Service;
                import com.missing.Unknown;

                @Service
                public class Shipment {
                    private Unknown unknown;
                    public boolean isCancellable() { return unknown != null; }
                }
                """)).isEmpty();
    }

    @Test
    void reportsAMethodBodyWithoutItsSignature() {
        String broken = """
                public class Shipment {
                    public boolean isCancellable() {
                        return true;
                    }

                    /**
                     * Moves the shipment to next, recording an event.
                     */
                        Instant now = Instant.now();
                        events.add(event);
                        return event;
                    }
                }
                """;

        assertThat(JavaSyntaxChecker.problems(broken)).isNotEmpty()
                .allSatisfy(problem -> assertThat(problem).startsWith("line "))
                .hasSizeLessThanOrEqualTo(3);
    }

    @Test
    void reportsUnbalancedBraces() {
        assertThat(JavaSyntaxChecker.problems("class A { void f() { }")).isNotEmpty();
    }
}
