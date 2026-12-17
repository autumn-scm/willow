package com.willow.adapter.in.web;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.WeekFields;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class DashboardMetricsService {

    public record Summary(
            String currency,
            String projectId,
            int weeks,
            String generatedAt,
            List<WeeklyCost> weeklyCosts,
            List<ProjectWeekly> projectWeekly,
            List<MergeRequestWeekly> mergeRequestWeekly,
            List<CountRow> runsByUseCase,
            List<CountRow> runsByStatus,
            Kpis kpis) {}

    public record WeeklyCost(String week, double costEur, long tokensInput,
                             long tokensOutput, long runs, double costPercent) {}

    public record ProjectWeekly(
            String projectId, String week, double costEur, long tokensInput,
            long tokensOutput, long runs, long completedRuns, long failedRuns,
            long triageOverrides, long commentsResolved, long commentsDismissed,
            long mergedMergeRequests, long guardrailRedactions) {}

    public record MergeRequestWeekly(
            String projectId, String mergeRequestIid, String week, double costEur,
            long tokensInput, long tokensOutput, long runs, long completedRuns,
            long failedRuns, long commentsResolved, long commentsDismissed,
            long merged, long guardrailRedactions) {}

    public record CountRow(String name, long count) {}

    public record Kpis(
            Double costPerMergedFixEur,   // null until a fix has been merged
            double triageAccuracyPercent,
            double reviewUsefulnessPercent,
            Double fixRatePercent,        // null until Willow has opened a fix merge request
            long fixMergeRequestsOpened,
            long fixMergeRequestsMerged,  // merged without anyone else pushing to them
            long guardrailRedactions,
            long gitleaksLeakedSecrets) {}

    private record RunRow(String createdAt, String projectId, String useCase, String status, String targetType,
                          String targetIid, long tokensInput, long tokensOutput, double costEur) {}

    private record FeedbackRow(
            String projectId, String targetIid, String metricType, double metricValue, String recordedAt) {}

    private record ProjectWeekKey(String projectId, String week) {}

    private record MergeRequestWeekKey(String projectId, String targetIid, String week) {}

    private final JdbcClient jdbcClient;

    public DashboardMetricsService(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Summary summary(String projectId, int weeks) {
        String normalizedProjectId = projectId == null || projectId.isBlank() ? null : projectId.trim();
        int boundedWeeks = Math.max(1, Math.min(52, weeks));
        String startDate = reportingStartDate(boundedWeeks) + "T00:00:00.000Z";
        String where = " WHERE created_at >= :startDate";
        if (normalizedProjectId != null) {
            where += " AND project_id = :projectId";
        }

        JdbcClient.StatementSpec runsSpec = jdbcClient.sql("""
                        SELECT created_at, project_id, use_case, status, target_type, target_iid,
                               tokens_input, tokens_output, cost_eur
                        FROM kpi_logs
                        """ + where);
        runsSpec = runsSpec.param("startDate", startDate);
        if (normalizedProjectId != null) {
            runsSpec = runsSpec.param("projectId", normalizedProjectId);
        }
        List<RunRow> runs = runsSpec.query(DashboardMetricsService::runRow).list();

        JdbcClient.StatementSpec feedbackSpec = jdbcClient.sql("""
                        SELECT project_id, target_iid, metric_type, metric_value, recorded_at
                        FROM kpi_feedback_events
                        """ + (normalizedProjectId == null
                        ? " WHERE recorded_at >= :startDate"
                        : " WHERE project_id = :projectId AND recorded_at >= :startDate"));
        feedbackSpec = feedbackSpec.param("startDate", startDate);
        if (normalizedProjectId != null) {
            feedbackSpec = feedbackSpec.param("projectId", normalizedProjectId);
        }
        List<FeedbackRow> feedback = feedbackSpec.query(DashboardMetricsService::feedbackRow).list();

        Map<String, WeeklyAccumulator> weekly = new LinkedHashMap<>();
        Map<ProjectWeekKey, ProjectAccumulator> projects = new LinkedHashMap<>();
        Map<MergeRequestWeekKey, MergeRequestAccumulator> mergeRequests = new LinkedHashMap<>();
        Map<String, Long> useCaseCounts = new LinkedHashMap<>();
        Map<String, Long> statusCounts = new LinkedHashMap<>();
        Set<String> knownMergeRequests = new LinkedHashSet<>();
        for (RunRow run : runs) {
            useCaseCounts.put(run.useCase(), useCaseCounts.getOrDefault(run.useCase(), 0L) + 1L);
            statusCounts.put(run.status(), statusCounts.getOrDefault(run.status(), 0L) + 1L);
            String week = isoWeek(run.createdAt());
            weekly.computeIfAbsent(week, ignored -> new WeeklyAccumulator())
                    .add(run.tokensInput(), run.tokensOutput(), run.costEur());
            projects.computeIfAbsent(new ProjectWeekKey(run.projectId(), week), ignored -> new ProjectAccumulator())
                    .add(run);
            if ("MERGE_REQUEST".equals(run.targetType())) {
                knownMergeRequests.add(run.projectId() + ":" + run.targetIid());
                mergeRequests.computeIfAbsent(
                                new MergeRequestWeekKey(run.projectId(), run.targetIid(), week),
                                ignored -> new MergeRequestAccumulator())
                        .add(run);
            }
        }
        for (FeedbackRow row : feedback) {
            String week = isoWeek(row.recordedAt());
            projects.computeIfAbsent(new ProjectWeekKey(row.projectId(), week), ignored -> new ProjectAccumulator())
                    .add(row);
            if (row.targetIid() != null && isMergeRequestFeedback(row.metricType())
                    && ("MR_MERGED".equals(row.metricType())
                    || knownMergeRequests.contains(row.projectId() + ":" + row.targetIid()))) {
                mergeRequests.computeIfAbsent(
                                new MergeRequestWeekKey(row.projectId(), row.targetIid(), week),
                                ignored -> new MergeRequestAccumulator())
                        .add(row);
            }
        }
        List<String> weekKeys = reportingWeeks(boundedWeeks);
        weekKeys.forEach(week -> weekly.putIfAbsent(week, new WeeklyAccumulator()));
        double maxWeeklyCost = weekly.values().stream().mapToDouble(value -> value.costEur).max().orElse(0.0);
        List<WeeklyCost> weeklyCosts = weekly.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> {
                    WeeklyAccumulator value = entry.getValue();
                    double percent = maxWeeklyCost == 0 ? 0.0 : value.costEur * 100.0 / maxWeeklyCost;
                    return new WeeklyCost(entry.getKey(), round(value.costEur),
                            value.tokensInput, value.tokensOutput, value.runs, round(percent));
                })
                .toList();

        long triageRuns = runs.stream().filter(run -> "TRIAGE".equals(run.useCase())).count();
        long triageOverrides = feedback.stream()
                .filter(row -> "TRIAGE_OVERRIDDEN".equals(row.metricType))
                .mapToLong(row -> (long) row.metricValue)
                .sum();
        double triageAccuracy = percentageWithoutDuplicates(triageRuns, triageOverrides);

        long resolved = feedback.stream()
                .filter(row -> "COMMENT_RESOLVED".equals(row.metricType)).mapToLong(row -> (long) row.metricValue).sum();
        long dismissed = feedback.stream()
                .filter(row -> "COMMENT_DISMISSED".equals(row.metricType)).mapToLong(row -> (long) row.metricValue).sum();
        double reviewUsefulness = resolved + dismissed == 0 ? 0.0 : roundPercent((double) resolved * 100 / (resolved + dismissed));

        FixOutcomes fixes = fixOutcomes(normalizedProjectId, startDate);
        long guardrailRedactions = feedback.stream()
                .filter(row -> "GUARDRAIL_REDACTION".equals(row.metricType))
                .mapToLong(row -> (long) row.metricValue).sum();
        long gitleaksLeaked = feedback.stream()
                .filter(row -> "GITLEAKS_LEAK".equals(row.metricType))
                .mapToLong(row -> (long) row.metricValue).sum();

        return new Summary(
                "EUR",
                normalizedProjectId,
                boundedWeeks,
                OffsetDateTime.now().toInstant().toString(),
                weeklyCosts,
                projects.entrySet().stream()
                        .sorted((left, right) -> {
                            int byWeek = left.getKey().week().compareTo(right.getKey().week());
                            return byWeek != 0 ? byWeek
                                    : left.getKey().projectId().compareTo(right.getKey().projectId());
                        })
                        .map(entry -> entry.getValue().toRow(entry.getKey()))
                        .toList(),
                mergeRequests.entrySet().stream()
                        .sorted((left, right) -> {
                            int byWeek = left.getKey().week().compareTo(right.getKey().week());
                            if (byWeek != 0) {
                                return byWeek;
                            }
                            int byProject = left.getKey().projectId().compareTo(right.getKey().projectId());
                            return byProject != 0 ? byProject
                                    : left.getKey().targetIid().compareTo(right.getKey().targetIid());
                        })
                        .map(entry -> entry.getValue().toRow(entry.getKey()))
                        .toList(),
                useCaseCounts.entrySet().stream().map(entry -> new CountRow(entry.getKey(), entry.getValue())).toList(),
                statusCounts.entrySet().stream().map(entry -> new CountRow(entry.getKey(), entry.getValue())).toList(),
                new Kpis(fixes.costPerMergedFixEur(), triageAccuracy, reviewUsefulness, fixes.fixRatePercent(),
                        fixes.opened(), fixes.merged(), guardrailRedactions, gitleaksLeaked));
    }

    private record FixOutcomes(long opened, long merged, double costEur) {
        Double fixRatePercent() {
            return opened == 0 ? null : round(merged * 100.0 / opened);
        }

        Double costPerMergedFixEur() {
            return merged == 0 ? null : round(costEur / merged);
        }
    }

    /**
     * The cohort is the merge requests Willow opened in the period; a later merge still counts. Cost
     * is everything spent on those merge requests plus the period's fix runs that produced none.
     */
    private FixOutcomes fixOutcomes(String projectId, String startDate) {
        String projectFilter = projectId == null ? "" : " AND project_id = :projectId";
        JdbcClient.StatementSpec spec = jdbcClient.sql("""
                        WITH fix_mrs AS (
                            SELECT project_id, proposed_merge_request_iid AS iid, SUM(cost_eur) AS cost_eur
                            FROM kpi_logs
                            WHERE proposed_merge_request_iid IS NOT NULL %1$s
                            GROUP BY project_id, proposed_merge_request_iid
                            HAVING MIN(created_at) >= :startDate
                        )
                        SELECT COUNT(*) AS opened,
                               COALESCE(SUM(
                                   EXISTS (SELECT 1 FROM kpi_feedback_events f
                                           WHERE f.project_id = m.project_id AND f.target_iid = m.iid
                                             AND f.metric_type = 'MR_MERGED')
                                   AND NOT EXISTS (SELECT 1 FROM kpi_feedback_events f
                                           WHERE f.project_id = m.project_id AND f.target_iid = m.iid
                                             AND f.metric_type = 'MR_HUMAN_EDITED')), 0) AS merged,
                               COALESCE(SUM(m.cost_eur), 0)
                               + (SELECT COALESCE(SUM(cost_eur), 0) FROM kpi_logs
                                  WHERE proposed_merge_request_iid IS NULL
                                    AND (fix_attempt = 1 OR use_case IN ('ISSUE_FIX', 'COMMENT_FIX'))
                                    AND created_at >= :startDate %1$s) AS cost_eur
                        FROM fix_mrs m
                        """.formatted(projectFilter))
                .param("startDate", startDate);
        if (projectId != null) {
            spec = spec.param("projectId", projectId);
        }
        return spec.query((rs, row) -> new FixOutcomes(
                        rs.getLong("opened"), rs.getLong("merged"), rs.getDouble("cost_eur")))
                .single();
    }

    private static RunRow runRow(ResultSet rs, int rowNum) throws SQLException {
        return new RunRow(rs.getString("created_at"), rs.getString("project_id"), rs.getString("use_case"), rs.getString("status"),
                rs.getString("target_type"), rs.getString("target_iid"),
                rs.getLong("tokens_input"), rs.getLong("tokens_output"), rs.getDouble("cost_eur"));
    }

    private static FeedbackRow feedbackRow(ResultSet rs, int rowNum) throws SQLException {
        return new FeedbackRow(rs.getString("project_id"), rs.getString("target_iid"),
                rs.getString("metric_type"), rs.getDouble("metric_value"), rs.getString("recorded_at"));
    }

    private static boolean isMergeRequestFeedback(String metricType) {
        return "COMMENT_RESOLVED".equals(metricType) || "COMMENT_DISMISSED".equals(metricType)
                || "MR_MERGED".equals(metricType) || "GITLEAKS_LEAK".equals(metricType);
    }

    private static List<String> reportingWeeks(int weeks) {
        LocalDate firstMonday = reportingStartDate(weeks);
        LocalDate currentMonday = firstMonday.plusWeeks(weeks - 1L);
        List<String> keys = new ArrayList<>();
        for (LocalDate monday = firstMonday; !monday.isAfter(currentMonday); monday = monday.plusWeeks(1)) {
            keys.add(isoWeek(monday.toString()));
        }
        return keys;
    }

    private static LocalDate reportingStartDate(int weeks) {
        LocalDate currentMonday = LocalDate.now(java.time.ZoneOffset.UTC)
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        return currentMonday.minusWeeks(weeks - 1L);
    }

    private static double percentageWithoutDuplicates(long total, long unfavorable) {
        if (total == 0) {
            return 0.0;
        }
        return roundPercent(Math.max(0.0, (double) (total - Math.min(total, unfavorable)) * 100 / total));
    }

    private static double roundPercent(double value) {
        return round(value);
    }

    private static double round(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static String isoWeek(String createdAt) {
        try {
            String datePart = createdAt == null ? "" : createdAt.substring(0, 10);
            LocalDate date = LocalDate.parse(datePart, DateTimeFormatter.ISO_LOCAL_DATE);
            WeekFields fields = WeekFields.ISO;
            int week = date.get(fields.weekOfWeekBasedYear());
            int year = date.get(fields.weekBasedYear());
            return String.format(Locale.ROOT, "%04d-W%02d", year, week);
        } catch (RuntimeException exception) {
            return "unknown";
        }
    }

    private static final class WeeklyAccumulator {
        private long tokensInput;
        private long tokensOutput;
        private long runs;
        private double costEur;

        private void add(long input, long output, double cost) {
            tokensInput += input;
            tokensOutput += output;
            costEur += cost;
            runs++;
        }
    }

    private static final class ProjectAccumulator {
        private double costEur;
        private long tokensInput;
        private long tokensOutput;
        private long runs;
        private long completedRuns;
        private long failedRuns;
        private long triageOverrides;
        private long commentsResolved;
        private long commentsDismissed;
        private long mergedMergeRequests;
        private long guardrailRedactions;

        private void add(RunRow run) {
            costEur += run.costEur();
            tokensInput += run.tokensInput();
            tokensOutput += run.tokensOutput();
            runs++;
            if ("COMPLETED".equals(run.status())) {
                completedRuns++;
            }
            if ("FAILED".equals(run.status()) || "BUDGET_EXCEEDED".equals(run.status())) {
                failedRuns++;
            }
        }

        private void add(FeedbackRow feedback) {
            long value = (long) feedback.metricValue();
            switch (feedback.metricType()) {
                case "TRIAGE_OVERRIDDEN" -> triageOverrides += value;
                case "COMMENT_RESOLVED" -> commentsResolved += value;
                case "COMMENT_DISMISSED" -> commentsDismissed += value;
                case "MR_MERGED" -> mergedMergeRequests += value;
                case "GUARDRAIL_REDACTION" -> guardrailRedactions += value;
                default -> { }
            }
        }

        private ProjectWeekly toRow(ProjectWeekKey key) {
            return new ProjectWeekly(key.projectId(), key.week(), round(costEur), tokensInput, tokensOutput,
                    runs, completedRuns, failedRuns, triageOverrides, commentsResolved, commentsDismissed,
                    mergedMergeRequests, guardrailRedactions);
        }
    }

    private static final class MergeRequestAccumulator {
        private double costEur;
        private long tokensInput;
        private long tokensOutput;
        private long runs;
        private long completedRuns;
        private long failedRuns;
        private long commentsResolved;
        private long commentsDismissed;
        private long merged;
        private long guardrailRedactions;

        private void add(RunRow run) {
            costEur += run.costEur();
            tokensInput += run.tokensInput();
            tokensOutput += run.tokensOutput();
            runs++;
            if ("COMPLETED".equals(run.status())) {
                completedRuns++;
            }
            if ("FAILED".equals(run.status()) || "BUDGET_EXCEEDED".equals(run.status())) {
                failedRuns++;
            }
        }

        private void add(FeedbackRow feedback) {
            long value = (long) feedback.metricValue();
            switch (feedback.metricType()) {
                case "COMMENT_RESOLVED" -> commentsResolved += value;
                case "COMMENT_DISMISSED" -> commentsDismissed += value;
                case "MR_MERGED" -> merged += value;
                case "GITLEAKS_LEAK" -> guardrailRedactions += value;
                default -> { }
            }
        }

        private MergeRequestWeekly toRow(MergeRequestWeekKey key) {
            return new MergeRequestWeekly(key.projectId(), key.targetIid(), key.week(), round(costEur),
                    tokensInput, tokensOutput, runs, completedRuns, failedRuns, commentsResolved,
                    commentsDismissed, merged, guardrailRedactions);
        }
    }

}
