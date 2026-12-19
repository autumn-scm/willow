package com.willow.domain.service;

import com.willow.domain.model.EditBlock;
import com.willow.domain.service.EditBlockApplier.EditApplyException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EditBlockApplierTest {

    private static final String FILE = "class Parser {\n    void parse() {}\n    void reset() {}\n}\n";

    @Test
    void appliesEditsInOrderToTheTextLeftByThePreviousEdit() {
        String result = EditBlockApplier.apply(FILE, List.of(
                new EditBlock("void parse() {}", "void parse() { check(); }"),
                new EditBlock("check();", "check(); log();")));

        assertThat(result).isEqualTo("class Parser {\n    void parse() { check(); log(); }\n    void reset() {}\n}\n");
    }

    @Test
    void rejectsSearchTextThatIsNotInTheFile() {
        assertThatThrownBy(() -> EditBlockApplier.apply(FILE, List.of(new EditBlock("void missing()", "x"))))
                .isInstanceOf(EditApplyException.class)
                .hasMessageContaining("Edit 1")
                .hasMessageContaining("not found")
                .hasMessageContaining("void missing()");
    }

    @Test
    void rejectsSearchTextThatMatchesMoreThanOnePlace() {
        assertThatThrownBy(() -> EditBlockApplier.apply(FILE, List.of(new EditBlock("() {}", "() { }"))))
                .isInstanceOf(EditApplyException.class)
                .hasMessageContaining("matches 2 places")
                // Each place is named with the line after it, so the retry can pick a unique line.
                .hasMessageContaining("- line 2, followed by \"void reset() {}\"")
                .hasMessageContaining("- line 3, followed by \"}\"")
                .hasMessageContaining("insertAtEnd");
    }

    @Test
    void rejectsEditsThatChangeNothingAndEmptyEditLists() {
        assertThatThrownBy(() -> EditBlockApplier.apply(FILE, List.of(new EditBlock("void reset() {}", "void reset() {}"))))
                .isInstanceOf(EditBlockApplier.NoChangeException.class)
                .hasMessageContaining("do not change the file");
        assertThatThrownBy(() -> EditBlockApplier.apply(FILE, List.of()))
                .isInstanceOf(EditApplyException.class);
        assertThatThrownBy(() -> EditBlockApplier.apply(null, List.of(new EditBlock("a", "b"))))
                .isInstanceOf(EditApplyException.class);
    }

    @Test
    void matchesMultiLineSearchTextInFilesWithWindowsLineEndings() {
        String crlf = FILE.replace("\n", "\r\n");

        String result = EditBlockApplier.apply(crlf, List.of(new EditBlock(
                "    void parse() {}\n    void reset() {}", "    void parse() {}")));

        assertThat(result).isEqualTo("class Parser {\r\n    void parse() {}\r\n}\r\n");
    }

    @Test
    void deletesTextWhenReplacementIsEmpty() {
        assertThat(EditBlockApplier.apply(FILE, List.of(new EditBlock("    void reset() {}\n", null))))
                .isEqualTo("class Parser {\n    void parse() {}\n}\n");
    }

    @Test
    void matchesAcrossDifferentIndentationAndReindentsTheReplacement() {
        String file = "class Web {\n"
                + "    @GetMapping(\"/{id}\")\n"
                + "    public Object get() {\n"
                + "        return service.get();\n"
                + "    }\n"
                + "}\n";

        // The model dropped the outer indentation of its copy of the method.
        String result = EditBlockApplier.apply(file, List.of(new EditBlock(
                "@GetMapping(\"/{id}\")\npublic Object get() {\n    return service.get();\n}",
                "@GetMapping(\"/{id}\")\n@PreAuthorize(\"hasRole('CUSTOMER')\")\npublic Object get() {\n"
                        + "    return service.get();\n}")));

        assertThat(result).isEqualTo("class Web {\n"
                + "    @GetMapping(\"/{id}\")\n"
                + "    @PreAuthorize(\"hasRole('CUSTOMER')\")\n"
                + "    public Object get() {\n"
                + "        return service.get();\n"
                + "    }\n"
                + "}\n");
    }

    @Test
    void ignoresTrailingWhitespaceAndKeepsWindowsLineEndings() {
        String file = "class A {\r\n    int a = 1;   \r\n    int b = 2;\r\n}\r\n";

        String result = EditBlockApplier.apply(file, List.of(new EditBlock(
                "    int a = 1;\n    int b = 2;\n", "    int a = 1;\n    int b = 3;\n")));

        assertThat(result).isEqualTo("class A {\r\n    int a = 1;\r\n    int b = 3;\r\n}\r\n");
    }

    @Test
    void indentationInsensitiveMatchStillHasToBeUnique() {
        String file = "class A {\n    void a() {\n        run();\n    }\n    void b() {\n        run();\n    }\n}\n";

        assertThatThrownBy(() -> EditBlockApplier.apply(file, List.of(new EditBlock("run();", "go();"))))
                .isInstanceOf(EditApplyException.class)
                .hasMessageContaining("places");
        assertThatThrownBy(() -> EditBlockApplier.apply(file, List.of(new EditBlock("  run();", "go();"))))
                .isInstanceOf(EditApplyException.class)
                .hasMessageContaining("places");
    }

    @Test
    void failureNamesTheFirstSearchLineThatDiffersFromTheFile() {
        String file = "class Web {\n"
                + "    @GetMapping(\"/{id}\")\n"
                + "    public Shipment get(Long id) {\n"
                + "        return service.get(id);\n"
                + "    }\n"
                + "}\n";

        assertThatThrownBy(() -> EditBlockApplier.apply(file, List.of(new EditBlock(
                "@GetMapping(\"/{id}\")\npublic ShipmentResponse get(@PathVariable Long id) {",
                "replacement"))))
                .isInstanceOf(EditApplyException.class)
                .hasMessageContaining("Edit 1: the search text was not found")
                .hasMessageContaining("Its first 1 line(s) match the file from line 2")
                .hasMessageContaining("search line 2 (\"public ShipmentResponse get(@PathVariable Long id) {\")")
                .hasMessageContaining("file line 3 (\"public Shipment get(Long id) {\")");
    }

    @Test
    void failureWhenNoSearchLineExistsInTheFileKeepsTheShortMessage() {
        assertThatThrownBy(() -> EditBlockApplier.apply(FILE, List.of(new EditBlock("void nothing()", "x"))))
                .isInstanceOf(EditApplyException.class)
                .hasMessageContaining("not found in the file")
                .hasMessageContaining("void nothing()");
    }

    @Test
    void editBlockRequiresSearchText() {
        assertThatThrownBy(() -> new EditBlock("", "x")).isInstanceOf(IllegalArgumentException.class);
    }

    private static final String CONTROLLER = "class Web {\n"
            + "    @PostMapping(\"/{id}/cancel\")\n"
            + "    public void cancel(Long id) {\n"
            + "        service.cancel(id);\n"
            + "    }\n"
            + "}\n";

    @Test
    void insertAfterAndBeforeAddLinesNextToAOneLineAnchorWithoutTouchingAnythingElse() {
        String result = EditBlockApplier.apply(CONTROLLER, List.of(
                EditBlock.insertAfter("service.cancel(id);", "log.info(\"cancelled\");"),
                EditBlock.insertBefore("@PostMapping(\"/{id}/cancel\")",
                        "@PostMapping(\"/{id}/deactivate\")\npublic void deactivate(Long id) {}\n")));

        assertThat(result).isEqualTo("class Web {\n"
                + "    @PostMapping(\"/{id}/deactivate\")\n"
                + "    public void deactivate(Long id) {}\n"
                + "    @PostMapping(\"/{id}/cancel\")\n"
                + "    public void cancel(Long id) {\n"
                + "        service.cancel(id);\n"
                + "        log.info(\"cancelled\");\n"
                + "    }\n"
                + "}\n");
    }

    @Test
    void insertKeepsTextThatAlreadyHasIndentationAndFollowsCrlfFiles() {
        String result = EditBlockApplier.apply(CONTROLLER.replace("\n", "\r\n"), List.of(
                EditBlock.insertAfter("public void cancel(Long id) {", "        run();\n")));

        assertThat(result).isEqualTo(("class Web {\n"
                + "    @PostMapping(\"/{id}/cancel\")\n"
                + "    public void cancel(Long id) {\n"
                + "        run();\n"
                + "        service.cancel(id);\n"
                + "    }\n"
                + "}\n").replace("\n", "\r\n"));
    }

    @Test
    void insertAnchorThatIsMissingOrNotUniqueIsRejected() {
        assertThatThrownBy(() -> EditBlockApplier.apply(CONTROLLER,
                List.of(EditBlock.insertAfter("void nothing()", "x();"))))
                .isInstanceOf(EditApplyException.class).hasMessageContaining("not found");
        assertThatThrownBy(() -> EditBlockApplier.apply(CONTROLLER.replace("service.cancel(id);", "}"),
                List.of(EditBlock.insertAfter("}", "x();"))))
                .isInstanceOf(EditApplyException.class).hasMessageContaining("places");
        assertThatThrownBy(() -> EditBlock.insertAfter("service.cancel(id);", "  "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("text to insert");
    }

    @Test
    void failureShowsWhatTheFileReallyHasWhereTheSearchDiverges() {
        // The model guessed that an "events" endpoint follows the first lines; the file has "cancel" there.
        assertThatThrownBy(() -> EditBlockApplier.apply(CONTROLLER, List.of(new EditBlock(
                "class Web {\n@PostMapping(\"/{id}/events\")", "x"))))
                .isInstanceOf(EditApplyException.class)
                .hasMessageContaining("Its first 1 line(s) match the file from line 1")
                .hasMessageContaining("search line 2 (\"@PostMapping(\"/{id}/events\")\")")
                .hasMessageContaining("The file reads there:\nclass Web {\n    @PostMapping(\"/{id}/cancel\")\n"
                        + "    public void cancel(Long id) {");
    }

    @Test
    void insertAtEndAddsAMemberBeforeTheClosingBraceOfTheClass() {
        String result = EditBlockApplier.apply(FILE, List.of(EditBlock.insertAtEnd("@Test\nvoid added() {}")));

        assertThat(result).isEqualTo("class Parser {\n    void parse() {}\n    void reset() {}\n\n"
                + "    @Test\n    void added() {}\n}\n");
    }

    @Test
    void insertAtEndKeepsGivenIndentationAndWorksOnEmptyClassesAndWindowsLineEndings() {
        assertThat(EditBlockApplier.apply("class Empty {\n}\n",
                List.of(EditBlock.insertAtEnd("void added() {}"))))
                .isEqualTo("class Empty {\n    void added() {}\n}\n");
        assertThat(EditBlockApplier.apply(FILE.replace("\n", "\r\n"),
                List.of(EditBlock.insertAtEnd("  void added() {}\n"))))
                .isEqualTo("class Parser {\r\n    void parse() {}\r\n    void reset() {}\r\n\r\n"
                        + "  void added() {}\r\n}\r\n");
    }

    @Test
    void insertAtEndAppendsToAFileThatDoesNotEndWithABrace() {
        assertThat(EditBlockApplier.apply("a=1\n", List.of(EditBlock.insertAtEnd("b=2"))))
                .isEqualTo("a=1\nb=2\n");
    }
}
