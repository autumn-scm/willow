package com.willow.adapter.in.web;

import com.willow.adapter.config.ConfigurationValueNormalizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Read side of the dashboard drill-down: activity overview, task search and per-item runs with steps. */
@Service
public class DashboardTaskService {

    static final int PAGE_SIZE = 50;
    private static final int RECENT_ITEMS = 25;

    private static final String ITEM_TYPE = "COALESCE(k.item_type, k.target_type)";
    private static final String ITEM_IID = "COALESCE(k.item_iid, k.target_iid)";
    /** Latest known location of the run's project, so runs without one still get a link. */
    private static final String PROJECT_COLUMNS = """
            (SELECT p.project_web_url FROM kpi_logs p WHERE p.project_id = k.project_id
                AND p.project_web_url IS NOT NULL ORDER BY p.created_at DESC LIMIT 1) AS web_url,
            (SELECT p.project_path FROM kpi_logs p WHERE p.project_id = k.project_id
                AND p.project_path IS NOT NULL ORDER BY p.created_at DESC LIMIT 1) AS path
            """;

    public record Link(String url, String label) {}

    public record Activity(long mergeRequestsReviewed, long issuesTriaged, long mergeRequestsSecurityChecked,
                           long issueFixes, long commentFixes, long pipelineFailures) {}

    public record ItemRow(String projectId, String project, String type, String iid, String label,
                          long runs, double costEur, String lastRunAt, Link link) {}

    public record Overview(Activity activity, List<ItemRow> recentItems) {}

    public record TaskRow(String id, String createdAt, String projectId, String project, String useCase,
                          String status, String type, String iid, String label, String models,
                          long tokensInput, long tokensOutput, double costEur, long durationMs,
                          String decision, Link link) {}

    public record SearchResult(String project, String issue, String mr, int page, boolean hasNext,
                               long total, double totalCostEur, List<TaskRow> tasks) {}

    public record Step(int seq, String callType, String port, String operation, String status, String errorType,
                       String model, long tokensInput, long tokensOutput, double costEur, long durationMs) {}

    public record Run(TaskRow task, List<Step> steps) {}

    public record Item(String projectId, String project, String label, Link link, double costEur,
                       long tokensInput, long tokensOutput, long durationMs, List<Run> runs) {}

    private final JdbcClient jdbcClient;
    private final String gitLabWebRoot;

    public DashboardTaskService(JdbcClient jdbcClient,
                                @Value("${willow.gitlab.base-url:}") String gitLabApiUrl) {
        this.jdbcClient = jdbcClient;
        String url = ConfigurationValueNormalizer.unquote(gitLabApiUrl);
        this.gitLabWebRoot = url == null ? "" : url.replaceFirst("/api/v4/?$", "").replaceFirst("/+$", "");
    }

    public Overview overview(String projectId, int weeks) {
        Map<String, Object> params = new LinkedHashMap<>();
        String where = " WHERE k.created_at >= :startDate";
        params.put("startDate", LocalDate.now(ZoneOffset.UTC)
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .minusWeeks(Math.max(1, Math.min(52, weeks)) - 1L) + "T00:00:00.000Z");
        if (projectId != null && !projectId.isBlank()) {
            where += " AND k.project_id = :projectId";
            params.put("projectId", projectId.trim());
        }

        Map<String, long[]> completed = new LinkedHashMap<>();
        jdbcClient.sql("SELECT k.use_case, COUNT(*) AS runs, COUNT(DISTINCT k.project_id || ':' || "
                        + ITEM_IID + ") AS items FROM kpi_logs k" + where
                        + " AND k.status = 'COMPLETED' GROUP BY k.use_case")
                .params(params)
                .query((rs, row) -> completed.put(rs.getString("use_case"),
                        new long[] {rs.getLong("runs"), rs.getLong("items")}))
                .list();
        Activity activity = new Activity(
                items(completed, "MR_REVIEW"), items(completed, "TRIAGE"), items(completed, "SECURITY_CHECK"),
                runs(completed, "ISSUE_FIX"), runs(completed, "COMMENT_FIX"), runs(completed, "PIPELINE_FIX"));

        List<ItemRow> recent = jdbcClient.sql("SELECT k.project_id, " + ITEM_TYPE + " AS type, "
                        + ITEM_IID + " AS iid, COUNT(*) AS runs, SUM(k.cost_eur) AS cost, "
                        + "MAX(k.created_at) AS last_run, " + PROJECT_COLUMNS + " FROM kpi_logs k" + where
                        + " GROUP BY k.project_id, type, iid ORDER BY last_run DESC LIMIT " + RECENT_ITEMS)
                .params(params)
                .query((rs, row) -> {
                    String id = rs.getString("project_id");
                    String type = rs.getString("type");
                    String iid = rs.getString("iid");
                    return new ItemRow(id, projectName(id, rs.getString("path")), slug(type), iid, label(type, iid),
                            rs.getLong("runs"), rs.getDouble("cost"), timestamp(rs.getString("last_run")),
                            link(rs.getString("web_url"), id, type, iid));
                })
                .list();
        return new Overview(activity, recent);
    }

    /**
     * All tasks, newest first. The project matches its ID or part of its path; issue and MR match
     * the IID, and when both are given either one matches.
     */
    public SearchResult search(String project, String issue, String mr, int page) {
        String projectQuery = trimmed(project, "");
        String issueIid = trimmed(issue, "#");
        String mrIid = trimmed(mr, "!");
        int currentPage = Math.max(1, Math.min(page, 100_000));

        Map<String, Object> params = new LinkedHashMap<>();
        List<String> conditions = new ArrayList<>();
        if (!projectQuery.isEmpty()) {
            conditions.add("(k.project_id = :project OR k.project_id IN (SELECT project_id FROM kpi_logs "
                    + "WHERE instr(lower(project_path), lower(:project)) > 0))");
            params.put("project", projectQuery);
        }
        List<String> targets = new ArrayList<>();
        if (!issueIid.isEmpty()) {
            targets.add("(" + ITEM_TYPE + " = 'ISSUE' AND " + ITEM_IID + " = :issue)");
            params.put("issue", issueIid);
        }
        if (!mrIid.isEmpty()) {
            targets.add("(" + ITEM_TYPE + " = 'MERGE_REQUEST' AND " + ITEM_IID + " = :mr)");
            params.put("mr", mrIid);
        }
        if (!targets.isEmpty()) {
            conditions.add("(" + String.join(" OR ", targets) + ")");
        }
        String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);

        record Totals(long count, double costEur) {}
        Totals totals = jdbcClient.sql("SELECT COUNT(*) AS total, COALESCE(SUM(k.cost_eur), 0) AS cost "
                        + "FROM kpi_logs k" + where)
                .params(params)
                .query((rs, row) -> new Totals(rs.getLong("total"), rs.getDouble("cost")))
                .single();
        List<TaskRow> tasks = tasks(where + " ORDER BY k.created_at DESC, k.id LIMIT " + PAGE_SIZE
                + " OFFSET " + (long) (currentPage - 1) * PAGE_SIZE, params);
        return new SearchResult(projectQuery, issueIid, mrIid, currentPage,
                (long) currentPage * PAGE_SIZE < totals.count(), totals.count(), totals.costEur(), tasks);
    }

    /** Every run of one issue, merge request or pipeline, oldest first, with its recorded steps. */
    public Optional<Item> item(String projectId, String type, String iid) {
        String itemType = switch (type) {
            case "mr" -> "MERGE_REQUEST";
            case "issue" -> "ISSUE";
            case "pipeline" -> "PIPELINE";
            default -> null;
        };
        if (itemType == null) {
            return Optional.empty();
        }
        Map<String, Object> params = Map.of("projectId", projectId, "type", itemType, "iid", iid);
        String where = " WHERE k.project_id = :projectId AND " + ITEM_TYPE + " = :type AND " + ITEM_IID + " = :iid";
        List<TaskRow> tasks = tasks(where + " ORDER BY k.created_at, k.id", params);
        if (tasks.isEmpty()) {
            return Optional.empty();
        }

        Map<String, List<Step>> steps = new LinkedHashMap<>();
        jdbcClient.sql("SELECT s.* FROM kpi_run_steps s JOIN kpi_logs k ON k.id = s.run_id" + where
                        + " ORDER BY s.run_id, s.seq")
                .params(params)
                .query((rs, row) -> steps.computeIfAbsent(rs.getString("run_id"), ignored -> new ArrayList<>())
                        .add(step(rs)))
                .list();

        TaskRow first = tasks.getFirst();
        return Optional.of(new Item(projectId, first.project(), first.label(), first.link(),
                tasks.stream().mapToDouble(task -> task.costEur()).sum(),
                tasks.stream().mapToLong(task -> task.tokensInput()).sum(),
                tasks.stream().mapToLong(task -> task.tokensOutput()).sum(),
                tasks.stream().mapToLong(task -> task.durationMs()).sum(),
                tasks.stream().map(task -> new Run(task, steps.getOrDefault(task.id(), List.of()))).toList()));
    }

    private List<TaskRow> tasks(String clauses, Map<String, Object> params) {
        return jdbcClient.sql("SELECT k.*, " + ITEM_TYPE + " AS type, " + ITEM_IID + " AS iid, "
                        + PROJECT_COLUMNS + " FROM kpi_logs k" + clauses)
                .params(params)
                .query((rs, row) -> taskRow(rs))
                .list();
    }

    private TaskRow taskRow(ResultSet rs) throws SQLException {
        String projectId = rs.getString("project_id");
        String type = rs.getString("type");
        String iid = rs.getString("iid");
        return new TaskRow(rs.getString("id"), timestamp(rs.getString("created_at")), projectId,
                projectName(projectId, rs.getString("path")), rs.getString("use_case"), rs.getString("status"),
                slug(type), iid, label(type, iid), rs.getString("model_used"),
                rs.getLong("tokens_input"), rs.getLong("tokens_output"), rs.getDouble("cost_eur"),
                rs.getLong("duration_ms"), rs.getString("decision_summary"),
                link(rs.getString("web_url"), projectId, type, iid));
    }

    private static Step step(ResultSet rs) throws SQLException {
        return new Step(rs.getInt("seq"), rs.getString("call_type"), rs.getString("port"),
                rs.getString("operation"), rs.getString("status"), rs.getString("error_type"),
                rs.getString("model"), rs.getLong("tokens_input"), rs.getLong("tokens_output"),
                rs.getDouble("cost_eur"), rs.getLong("duration_ms"));
    }

    /**
     * Deep link when a webhook told us the project's web address; otherwise the configured GitLab's
     * project page, which GitLab resolves from the numeric ID.
     */
    private Link link(String projectWebUrl, String projectId, String type, String iid) {
        if (isWebUrl(projectWebUrl)) {
            String path = switch (type) {
                case "MERGE_REQUEST" -> "merge_requests";
                case "ISSUE" -> "issues";
                default -> "pipelines";
            };
            return new Link(projectWebUrl.replaceFirst("/+$", "") + "/-/" + path + "/" + iid, "Open in GitLab");
        }
        if (isWebUrl(gitLabWebRoot) && projectId.matches("\\d+")) {
            return new Link(gitLabWebRoot + "/projects/" + projectId, "Open in GitLab");
        }
        return null;
    }

    private static boolean isWebUrl(String url) {
        return url != null && (url.startsWith("https://") || url.startsWith("http://"));
    }

    private static String slug(String type) {
        return switch (type) {
            case "MERGE_REQUEST" -> "mr";
            case "ISSUE" -> "issue";
            default -> "pipeline";
        };
    }

    private static String label(String type, String iid) {
        return switch (type) {
            case "MERGE_REQUEST" -> "MR !" + iid;
            case "ISSUE" -> "Issue #" + iid;
            default -> "Pipeline " + iid;
        };
    }

    private static String projectName(String projectId, String path) {
        return path == null ? projectId : path + " (" + projectId + ")";
    }

    private static String timestamp(String value) {
        return value == null || value.length() < 19 ? value : value.substring(0, 19).replace('T', ' ');
    }

    private static String trimmed(String value, String prefix) {
        String result = value == null ? "" : value.trim();
        return !prefix.isEmpty() && result.startsWith(prefix) ? result.substring(prefix.length()).trim() : result;
    }

    private static long runs(Map<String, long[]> counts, String useCase) {
        return counts.containsKey(useCase) ? counts.get(useCase)[0] : 0;
    }

    private static long items(Map<String, long[]> counts, String useCase) {
        return counts.containsKey(useCase) ? counts.get(useCase)[1] : 0;
    }
}
