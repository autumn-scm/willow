package com.willow.application.usecase;

import com.willow.domain.model.FileChange;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The files an issue fix will touch, decided before any code is written.
 *
 * @param knownContents   full current text of the files the planner has already read, by path
 * @param relatedContents text of files for reference only (types the issue and those files use), by path
 */
record FixPlan(String summary,
               String commitMessage,
               List<PlannedFile> files,
               Map<String, String> knownContents,
               Map<String, String> relatedContents) {

    FixPlan {
        files = List.copyOf(files);
        knownContents = Map.copyOf(knownContents);
        relatedContents = Map.copyOf(relatedContents);
    }

    record PlannedFile(String path, FileChange.Action action, String module, String instructions) {}

    /** Files generated together: those the planner put in one module, otherwise one file per step. */
    List<List<PlannedFile>> steps() {
        Map<String, List<PlannedFile>> grouped = new LinkedHashMap<>();
        for (PlannedFile file : files) {
            String key = file.module() == null || file.module().isBlank() ? "file:" + file.path()
                    : "module:" + file.module().strip().toLowerCase(java.util.Locale.ROOT);
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(file);
        }
        return List.copyOf(grouped.values());
    }
}
