package com.willow.application.usecase;

import com.sun.source.util.JavacTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Parses Java source text with the JDK's own parser, without a classpath or a build, to catch broken syntax
 * (a stray method body, an unclosed block) before a generated change is committed. It cannot see type
 * errors; CI still decides those. If the JDK compiler is not available at runtime, nothing is checked.
 */
final class JavaSyntaxChecker {

    private static final Logger LOGGER = LoggerFactory.getLogger(JavaSyntaxChecker.class);
    private static final AtomicBoolean WARNED_UNAVAILABLE = new AtomicBoolean();
    private static final int MAX_PROBLEMS = 3;

    private JavaSyntaxChecker() {
    }

    /** Syntax errors as {@code "line N: message"}, at most three; empty if the text parses or cannot be checked. */
    static List<String> problems(String source) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            warnUnavailable();
            return List.of();
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavaFileObject file = new SimpleJavaFileObject(URI.create("string:///Checked.java"),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        try {
            JavacTask task = (JavacTask) compiler.getTask(
                    null, null, diagnostics, List.of("-proc:none"), null, List.of(file));
            task.parse();
        } catch (IOException | ClassCastException | LinkageError exception) {
            warnUnavailable();
            return List.of();
        }
        List<String> problems = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR && problems.size() < MAX_PROBLEMS) {
                String message = diagnostic.getMessage(Locale.ROOT).lines().findFirst().orElse("").strip();
                String problem = "line " + diagnostic.getLineNumber() + ": " + message;
                if (!problems.contains(problem)) {
                    problems.add(problem);
                }
            }
        }
        return problems;
    }

    private static void warnUnavailable() {
        if (WARNED_UNAVAILABLE.compareAndSet(false, true)) {
            LOGGER.warn("The JDK compiler is not available, so generated Java is not checked for syntax errors "
                    + "(run Willow on a JDK, not a JRE)");
        }
    }
}
