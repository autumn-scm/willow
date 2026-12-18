package com.willow.application.usecase;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for issue fixing ({@code willow.fixer.*}). Missing values take the documented defaults.
 *
 * @param maxContextFiles       files found by name in the issue text and shown to the planner up front
 * @param maxFilesPerFix        a plan touching more files than this is not attempted; the issue is sent back
 *                              with a request to split it
 * @param maxPlanningRounds     model calls the planner may use, including rounds where it asks to read more files
 * @param maxFileRequestsPerRound files the planner may ask for in one round
 * @param maxTreePaths          repository paths listed to the planner (best keyword matches first)
 * @param maxPromptFileChars    characters of one file shown to a model; longer files are cut in the prompt only
 * @param stepAttempts          tries per generation step; a retry tells the model what was wrong with its output
 * @param planningBudgetShare   share of the run's tokens and EUR that planning may use (0.05 - 0.5)
 * @param stepMaxOutputTokens   output token limit of one generation step
 * @param maxRelatedFiles       files, found by type name in the issue and the files already read, shown read-only
 *                              so the model sees the types it uses (enums, DTOs); {@code 0} turns this off
 * @param maxCompletionRounds   times the fix may be checked against the issue and extended with what is still missing
 *                              before it is published; {@code 0} turns the completeness check off
 * @param completionBudgetShare share of the budget left after planning that is kept back for the completeness
 *                              check and its follow-up changes (0 - 0.6)
 */
@ConfigurationProperties(prefix = "willow.fixer")
public record FixerProperties(
        Integer maxContextFiles,
        Integer maxFilesPerFix,
        Integer maxPlanningRounds,
        Integer maxFileRequestsPerRound,
        Integer maxTreePaths,
        Integer maxPromptFileChars,
        Integer stepAttempts,
        Double planningBudgetShare,
        Integer stepMaxOutputTokens,
        Integer maxRelatedFiles,
        Integer maxCompletionRounds,
        Double completionBudgetShare
) {

    public static final int DEFAULT_MAX_CONTEXT_FILES = 8;

    public FixerProperties {
        maxContextFiles = require(maxContextFiles, DEFAULT_MAX_CONTEXT_FILES, 0, "max-context-files");
        maxFilesPerFix = require(maxFilesPerFix, 10, 1, "max-files-per-fix");
        maxPlanningRounds = require(maxPlanningRounds, 3, 1, "max-planning-rounds");
        maxFileRequestsPerRound = require(maxFileRequestsPerRound, 6, 1, "max-file-requests-per-round");
        maxTreePaths = require(maxTreePaths, 400, 0, "max-tree-paths");
        maxPromptFileChars = require(maxPromptFileChars, 30_000, 1_000, "max-prompt-file-chars");
        stepAttempts = require(stepAttempts, 2, 1, "step-attempts");
        stepMaxOutputTokens = require(stepMaxOutputTokens, 8_000, 256, "step-max-output-tokens");
        maxRelatedFiles = require(maxRelatedFiles, 6, 0, "max-related-files");
        maxCompletionRounds = require(maxCompletionRounds, 2, 0, "max-completion-rounds");
        if (completionBudgetShare == null) {
            completionBudgetShare = 0.3;
        }
        if (!Double.isFinite(completionBudgetShare) || completionBudgetShare < 0 || completionBudgetShare > 0.6) {
            throw new IllegalArgumentException("willow.fixer.completion-budget-share must be between 0 and 0.6");
        }
        if (planningBudgetShare == null) {
            planningBudgetShare = 0.25;
        }
        if (!Double.isFinite(planningBudgetShare) || planningBudgetShare < 0.05 || planningBudgetShare > 0.5) {
            throw new IllegalArgumentException("willow.fixer.planning-budget-share must be between 0.05 and 0.5");
        }
    }

    public static FixerProperties defaults() {
        return new FixerProperties(null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public FixerProperties withMaxContextFiles(int value) {
        return new FixerProperties(value, maxFilesPerFix, maxPlanningRounds, maxFileRequestsPerRound,
                maxTreePaths, maxPromptFileChars, stepAttempts, planningBudgetShare, stepMaxOutputTokens,
                maxRelatedFiles, maxCompletionRounds, completionBudgetShare);
    }

    public FixerProperties withMaxFilesPerFix(int value) {
        return new FixerProperties(maxContextFiles, value, maxPlanningRounds, maxFileRequestsPerRound,
                maxTreePaths, maxPromptFileChars, stepAttempts, planningBudgetShare, stepMaxOutputTokens,
                maxRelatedFiles, maxCompletionRounds, completionBudgetShare);
    }

    public FixerProperties withMaxRelatedFiles(int value) {
        return new FixerProperties(maxContextFiles, maxFilesPerFix, maxPlanningRounds, maxFileRequestsPerRound,
                maxTreePaths, maxPromptFileChars, stepAttempts, planningBudgetShare, stepMaxOutputTokens, value,
                maxCompletionRounds, completionBudgetShare);
    }

    public FixerProperties withMaxCompletionRounds(int value) {
        return new FixerProperties(maxContextFiles, maxFilesPerFix, maxPlanningRounds, maxFileRequestsPerRound,
                maxTreePaths, maxPromptFileChars, stepAttempts, planningBudgetShare, stepMaxOutputTokens,
                maxRelatedFiles, value, completionBudgetShare);
    }

    private static int require(Integer value, int fallback, int minimum, String name) {
        int resolved = value == null ? fallback : value;
        if (resolved < minimum) {
            throw new IllegalArgumentException("willow.fixer." + name + " must be at least " + minimum);
        }
        return resolved;
    }
}
