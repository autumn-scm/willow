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
 * @param repositoryPaths the repository paths shown to the planner (most related to the issue)
 */
record FixPlan(String summary,
               String commitMessage,
               List<PlannedFile> files,
               Map<String, String> knownContents,
               Map<String, String> relatedContents,
               List<String> repositoryPaths) {

    FixPlan {
        files = List.copyOf(files);
        knownContents = Map.copyOf(knownContents);
        relatedContents = Map.copyOf(relatedContents);
        repositoryPaths = List.copyOf(repositoryPaths);
    }

    /** A plan for what a completeness check found missing, generated against the fix's current file contents. */
    FixPlan followUp(List<PlannedFile> missingFiles, List<String> missing, Map<String, String> currentContents) {
        StringBuilder followUpSummary = new StringBuilder(summary)
                .append("\n\nThe changes made so far do not implement the whole issue yet. Still missing:");
        missing.forEach(item -> followUpSummary.append("\n- ").append(item));
        return new FixPlan(followUpSummary.toString(), commitMessage, missingFiles, currentContents,
                relatedContents, repositoryPaths);
    }

    record PlannedFile(String path, FileChange.Action action, String module, String instructions) {}

    /**
     * Most files one generation step is given. A model asked for many files in one answer tends to answer for a
     * few of them only, and every file it skips has to be asked for again.
     */
    static final int MAX_FILES_PER_STEP = 3;

    /**
     * Files generated together: those the planner put in one module, otherwise one file per step. A module with
     * more than {@link #MAX_FILES_PER_STEP} files is cut into steps of at most that many, in plan order.
     */
    List<List<PlannedFile>> steps() {
        Map<String, List<PlannedFile>> grouped = new LinkedHashMap<>();
        for (PlannedFile file : files) {
            String key = file.module() == null || file.module().isBlank() ? "file:" + file.path()
                    : "module:" + file.module().strip().toLowerCase(java.util.Locale.ROOT);
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(file);
        }
        List<List<PlannedFile>> steps = new ArrayList<>();
        for (List<PlannedFile> group : grouped.values()) {
            for (int start = 0; start < group.size(); start += MAX_FILES_PER_STEP) {
                steps.add(List.copyOf(group.subList(start, Math.min(group.size(), start + MAX_FILES_PER_STEP))));
            }
        }
        return List.copyOf(steps);
    }
}
