package com.willow.application.rules;

import java.util.List;

public record RepositoryRules(
        int version,
        EnabledUseCases enabledUseCases,
        Budgets budgets,
        Models models,
        Triage triage,
        Review review,
        RiskRules riskRules,
        Conventions conventions
) {
    public RepositoryRules {
        if (version != 1) {
            throw new IllegalArgumentException("Unsupported repository rules version: " + version);
        }
        enabledUseCases = enabledUseCases == null ? EnabledUseCases.defaults() : enabledUseCases;
        budgets = budgets == null ? new Budgets(0.25) : budgets;
        if (!Double.isFinite(budgets.maxCostEurPerJob()) || budgets.maxCostEurPerJob() <= 0) {
            throw new IllegalArgumentException("budgets.max_cost_eur_per_job must be positive and finite");
        }
        models = models == null ? new Models("local-ollama", "review-standard", "fixing") : models;
        triage = triage == null ? Triage.defaults() : triage;
        review = review == null ? Review.defaults() : review;
        riskRules = riskRules == null ? RiskRules.defaults() : riskRules;
        conventions = conventions == null ? Conventions.defaults() : conventions;
    }

    public static RepositoryRules defaults() {
        return new RepositoryRules(1, null, null, null, null, null, null, null);
    }

    public record EnabledUseCases(
            boolean triage,
            boolean issueFix,
            boolean mrReview,
            boolean commentFix,
            boolean pipelineFix,
            boolean securityCheck
    ) {
        static EnabledUseCases defaults() {
            return new EnabledUseCases(true, true, true, true, true, true);
        }
    }

    public record Budgets(double maxCostEurPerJob) {}

    public record Models(String triage, String mrReview, String fixing) {}

    public record Triage(
            String defaultTeamLabel,
            String acceptanceCriteriaHeading,
            boolean autoDraftAcceptanceCriteria,
            List<TriageRule> rules
    ) {
        public Triage {
            defaultTeamLabel = defaultTeamLabel == null ? "team::unassigned" : defaultTeamLabel;
            acceptanceCriteriaHeading = acceptanceCriteriaHeading == null
                    ? "## Acceptance Criteria" : acceptanceCriteriaHeading;
            rules = rules == null ? List.of() : List.copyOf(rules);
        }

        static Triage defaults() {
            return new Triage("team::unassigned", "## Acceptance Criteria", true, List.of());
        }
    }

    public record TriageRule(String name, List<String> ifKeywordsAny, List<String> addLabels, String priority) {
        public TriageRule {
            ifKeywordsAny = ifKeywordsAny == null ? List.of() : List.copyOf(ifKeywordsAny);
            addLabels = addLabels == null ? List.of() : List.copyOf(addLabels);
        }
    }

    public record Review(
            boolean skipDraftMrs,
            List<String> excludedPaths,
            List<String> skipAiReviewIfOnlyPaths,
            int maxInlineComments,
            double minCommentConfidence
    ) {
        public Review {
            excludedPaths = excludedPaths == null ? List.of() : List.copyOf(excludedPaths);
            skipAiReviewIfOnlyPaths = skipAiReviewIfOnlyPaths == null
                    ? List.of() : List.copyOf(skipAiReviewIfOnlyPaths);
            if (maxInlineComments < 0 || !Double.isFinite(minCommentConfidence)
                    || minCommentConfidence < 0 || minCommentConfidence > 1) {
                throw new IllegalArgumentException("Invalid review limits");
            }
        }

        static Review defaults() {
            return new Review(true, List.of(), List.of(), 8, 0.75);
        }
    }

    public record RiskRules(
            List<String> highRiskPaths,
            List<String> mediumRiskPaths,
            int highRiskLineThreshold,
            int mediumRiskLineThreshold
    ) {
        public RiskRules {
            highRiskPaths = highRiskPaths == null ? List.of() : List.copyOf(highRiskPaths);
            mediumRiskPaths = mediumRiskPaths == null ? List.of() : List.copyOf(mediumRiskPaths);
            if (highRiskLineThreshold < 0 || mediumRiskLineThreshold < 0) {
                throw new IllegalArgumentException("Risk line thresholds cannot be negative");
            }
        }

        static RiskRules defaults() {
            return new RiskRules(List.of(), List.of(), 400, 120);
        }
    }

    public record Conventions(List<ForbiddenImport> forbiddenImports, List<String> forbiddenLicenses) {
        public Conventions {
            forbiddenImports = forbiddenImports == null ? List.of() : List.copyOf(forbiddenImports);
            forbiddenLicenses = forbiddenLicenses == null ? List.of() : List.copyOf(forbiddenLicenses);
        }

        static Conventions defaults() {
            return new Conventions(List.of(), List.of());
        }
    }

    public record ForbiddenImport(String pattern, String reason) {}
}
