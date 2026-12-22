package com.willow.adapter.out.scm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.adapter.config.ConfigurationValueNormalizer;
import com.willow.domain.model.DiffFile;
import com.willow.domain.model.DiscussionThread;
import com.willow.domain.model.FileChange;
import com.willow.domain.model.IssueDetails;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.PipelineEvidence;
import com.willow.domain.port.out.ScmPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

@Component
public class GitLabAdapter implements ScmPort {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String baseUrl;

    @Autowired
    public GitLabAdapter(
            @Value("${willow.gitlab.base-url:${GITLAB_BASE_URL:https://gitlab.com/api/v4}}") String baseUrl,
            @Value("${willow.gitlab.private-token:${GITLAB_PRIVATE_TOKEN:}}") String privateToken,
            ObjectMapper objectMapper) {
        this(createClient(baseUrl, privateToken), objectMapper, baseUrl);
    }

    public GitLabAdapter(RestClient restClient, ObjectMapper objectMapper, String baseUrl) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.baseUrl = stripTrailingSlash(baseUrl);
    }

    public GitLabAdapter(String baseUrl, String privateToken) {
        this(createClient(baseUrl, privateToken), new ObjectMapper(), baseUrl);
    }

    public GitLabAdapter(RestClient restClient, String baseUrl) {
        this(restClient, new ObjectMapper(), baseUrl);
    }

    private static RestClient createClient(String baseUrl, String privateToken) {
        String normalizedBaseUrl = stripTrailingSlash(baseUrl);
        String normalizedPrivateToken = ConfigurationValueNormalizer.unquote(privateToken);
        return RestClient.builder()
                .baseUrl(normalizedBaseUrl)
                .defaultHeader("PRIVATE-TOKEN", normalizedPrivateToken == null ? "" : normalizedPrivateToken)
                .defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    private static String stripTrailingSlash(String value) {
        String normalized = ConfigurationValueNormalizer.unquote(value);
        if (normalized == null || normalized.isBlank()) {
            return "https://gitlab.com/api/v4";
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private String encodeProject(String projectId) {
        return encodePathSegment(projectId);
    }

    private String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private URI endpoint(String path) {
        return URI.create(baseUrl + path);
    }

    private JsonNode getJson(String uri) {
        String body = restClient.get()
                .uri(endpoint(uri))
                .retrieve()
                .body(String.class);
        try {
            return objectMapper.readTree(body == null ? "null" : body);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid GitLab JSON response", e);
        }
    }

    private static final int MAX_PAGES = 50;

    /** A list endpoint read page by page (GitLab returns 20 items by default), merged into one array. */
    private JsonNode getJsonPaged(String path) {
        com.fasterxml.jackson.databind.node.ArrayNode all = objectMapper.createArrayNode();
        String separator = path.contains("?") ? "&" : "?";
        int page = 1;
        for (int fetched = 0; fetched < MAX_PAGES; fetched++) {
            ResponseEntity<String> response = restClient.get()
                    .uri(endpoint(path + separator + "per_page=100&page=" + page))
                    .retrieve()
                    .toEntity(String.class);
            JsonNode array;
            try {
                array = objectMapper.readTree(response.getBody() == null ? "[]" : response.getBody());
            } catch (Exception exception) {
                throw new IllegalStateException("Invalid GitLab JSON response", exception);
            }
            if (!array.isArray()) {
                return array;
            }
            all.addAll((com.fasterxml.jackson.databind.node.ArrayNode) array);
            String nextPage = response.getHeaders().getFirst("X-Next-Page");
            if (nextPage == null || nextPage.isBlank()) {
                break;
            }
            try {
                page = Integer.parseInt(nextPage);
            } catch (NumberFormatException exception) {
                throw new IllegalStateException("GitLab returned an invalid page number", exception);
            }
        }
        return all;
    }

    private JsonNode sendJson(org.springframework.web.client.RestClient.RequestBodySpec spec, Object body) {
        String response = spec.contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
        try {
            return objectMapper.readTree(response == null ? "{}" : response);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid GitLab JSON response", e);
        }
    }

    @Override
    public IssueDetails getIssue(String projectId, String issueIid) {
        JsonNode n = getJson("/projects/" + encodeProject(projectId) + "/issues/" + issueIid);
        return new IssueDetails(
                text(n, "id"),
                text(n, "iid"),
                projectId,
                text(n, "title"),
                text(n, "description"),
                n.path("author").path("username").asText(null),
                stringList(n.path("labels")),
                text(n, "state"),
                text(n, "web_url"));
    }

    @Override
    public void updateIssueLabels(String projectId, String issueIid, List<String> addLabels, List<String> removeLabels) {
        java.util.Map<String, String> body = new java.util.LinkedHashMap<>();
        if (addLabels != null && !addLabels.isEmpty()) body.put("add_labels", String.join(",", addLabels));
        if (removeLabels != null && !removeLabels.isEmpty()) body.put("remove_labels", String.join(",", removeLabels));
        sendJson(restClient.put()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/issues/" + issueIid)), body);
    }

    @Override
    public void postIssueComment(String projectId, String issueIid, String markdownBody) {
        sendJson(restClient.post()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/issues/" + issueIid + "/notes")),
                java.util.Map.of("body", markdownBody));
    }

    @Override
    public boolean hasIssueCommentContaining(String projectId, String issueIid, String text) {
        JsonNode notes = getJsonPaged("/projects/" + encodeProject(projectId) + "/issues/" + issueIid + "/notes");
        if (notes.isArray()) {
            for (JsonNode note : notes) {
                String body = text(note, "body");
                if (body != null && body.contains(text)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public MergeRequestDetails getMergeRequest(String projectId, String mrIid) {
        JsonNode n = getJson("/projects/" + encodeProject(projectId) + "/merge_requests/" + mrIid);
        JsonNode refs = n.path("diff_refs");
        return new MergeRequestDetails(
                text(n, "id"),
                text(n, "iid"),
                projectId,
                text(n, "title"),
                text(n, "description"),
                text(n, "source_branch"),
                text(n, "target_branch"),
                text(refs, "head_sha"),
                text(refs, "base_sha"),
                text(refs, "start_sha"),
                n.path("draft").asBoolean(n.path("work_in_progress").asBoolean(false)),
                n.path("author").path("username").asText(null),
                stringList(n.path("labels")),
                text(n, "state"),
                text(n, "web_url"));
    }

    @Override
    public Optional<String> findOpenMergeRequestIidBySourceBranch(String projectId, String sourceBranch) {
        if (sourceBranch == null || sourceBranch.isBlank()) {
            throw new IllegalArgumentException("Source branch must not be blank");
        }
        JsonNode mergeRequests = getJson("/projects/" + encodeProject(projectId)
                + "/merge_requests?state=opened&source_branch=" + encodePathSegment(sourceBranch)
                + "&per_page=100");
        if (mergeRequests.isArray()) {
            for (JsonNode mergeRequest : mergeRequests) {
                if ("opened".equals(mergeRequest.path("state").asText())
                        && sourceBranch.equals(mergeRequest.path("source_branch").asText())) {
                    String iid = text(mergeRequest, "iid");
                    if (iid != null && !iid.isBlank()) {
                        return Optional.of(iid);
                    }
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public List<DiffFile> getMergeRequestDiffs(String projectId, String mrIid) {
        JsonNode array = getJsonPaged("/projects/" + encodeProject(projectId)
                + "/merge_requests/" + mrIid + "/diffs");
        List<DiffFile> result = new ArrayList<>();
        if (array.isArray()) {
            for (JsonNode n : array) {
                String rawDiff = text(n, "diff");
                String unifiedDiff = rawDiff == null ? "" : rawDiff;
                result.add(new DiffFile(
                        text(n, "old_path"),
                        text(n, "new_path"),
                        n.path("new_file").asBoolean(false),
                        n.path("deleted_file").asBoolean(false),
                        n.path("renamed_file").asBoolean(false),
                        unifiedDiff,
                        countChangedLines(unifiedDiff, '+'),
                        countChangedLines(unifiedDiff, '-')));
            }
        }
        return result;
    }

    /** Lines added or removed inside hunks; any file header before the first hunk is not counted. */
    private static int countChangedLines(String unifiedDiff, char marker) {
        int count = 0;
        boolean inHunk = false;
        for (String line : unifiedDiff.split("\\r?\\n", -1)) {
            if (line.startsWith("@@")) {
                inHunk = true;
            } else if (inHunk && !line.isEmpty() && line.charAt(0) == marker) {
                count++;
            }
        }
        return count;
    }

    @Override
    public List<String> getMergeRequestCommitMessages(String projectId, String mrIid) {
        JsonNode array = getJsonPaged("/projects/" + encodeProject(projectId)
                + "/merge_requests/" + mrIid + "/commits");
        List<String> messages = new ArrayList<>();
        if (array.isArray()) {
            for (JsonNode n : array) {
                messages.add(text(n, "message"));
            }
        }
        return messages;
    }

    @Override
    public List<DiscussionThread> getMergeRequestDiscussions(String projectId, String mrIid) {
        JsonNode array = getJsonPaged("/projects/" + encodeProject(projectId)
                + "/merge_requests/" + mrIid + "/discussions");
        List<DiscussionThread> result = new ArrayList<>();
        if (array.isArray()) {
            for (JsonNode discussion : array) {
                String discussionId = text(discussion, "id");
                JsonNode notes = discussion.path("notes");
                if (notes.isArray()) {
                    for (JsonNode note : notes) {
                        JsonNode position = note.path("position");
                        Integer newLine = position.has("new_line") && !position.get("new_line").isNull()
                                ? position.path("new_line").asInt() : null;
                        result.add(new DiscussionThread(
                                discussionId,
                                text(note, "id"),
                                note.path("author").path("username").asText(null),
                                text(note, "body"),
                                position.path("new_path").isMissingNode() ? null : text(position, "new_path"),
                                newLine,
                                note.path("resolved").asBoolean(false)));
                    }
                }
            }
        }
        return result;
    }

    @Override
    public void updateMergeRequest(String projectId, String mrIid, String newDescription,
                                   List<String> addLabels, List<String> removeLabels) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (newDescription != null) body.put("description", newDescription);
        if (addLabels != null && !addLabels.isEmpty()) body.put("add_labels", String.join(",", addLabels));
        if (removeLabels != null && !removeLabels.isEmpty()) body.put("remove_labels", String.join(",", removeLabels));
        sendJson(restClient.put()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/merge_requests/" + mrIid)),
                body);
    }

    @Override
    public void postMergeRequestComment(String projectId, String mrIid, String markdownBody) {
        sendJson(restClient.post()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/merge_requests/" + mrIid + "/notes")),
                java.util.Map.of("body", markdownBody));
    }

    @Override
    public void updateMergeRequestComment(String projectId, String mrIid, String noteId, String markdownBody) {
        sendJson(restClient.put()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/merge_requests/" + mrIid
                                + "/notes/" + encodePathSegment(noteId))),
                java.util.Map.of("body", markdownBody));
    }

    @Override
    public void postInlineDiffComment(String projectId, String mrIid, String headSha, String baseSha,
                                      String startSha, String filePath, int newLine, String markdownBody) {
        java.util.Map<String, Object> position = new java.util.LinkedHashMap<>();
        position.put("base_sha", baseSha);
        position.put("start_sha", startSha);
        position.put("head_sha", headSha);
        position.put("position_type", "text");
        position.put("new_path", filePath);
        position.put("old_path", filePath);
        position.put("new_line", newLine);

        sendJson(restClient.post()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/merge_requests/" + mrIid + "/discussions")),
                java.util.Map.of("body", markdownBody, "position", position));
    }

    @Override
    public void replyToDiscussion(String projectId, String mrIid, String discussionId, String markdownBody) {
        sendJson(restClient.post()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/merge_requests/" + mrIid
                                + "/discussions/" + encodePathSegment(discussionId) + "/notes")),
                java.util.Map.of("body", markdownBody));
    }

    @Override
    public Optional<String> getFileContent(String projectId, String filePath, String ref) {
        String uri = "/projects/" + encodeProject(projectId) + "/repository/files/"
                + URLEncoder.encode(filePath, StandardCharsets.UTF_8).replace("+", "%20")
                + "?ref=" + URLEncoder.encode(ref, StandardCharsets.UTF_8).replace("+", "%20");
        try {
            JsonNode n = getJson(uri);
            if (n.isMissingNode() || n.isNull()) return Optional.empty();
            if ("base64".equalsIgnoreCase(text(n, "encoding"))) {
                return Optional.of(new String(Base64.getDecoder().decode(text(n, "content").replace("\n", "")),
                        StandardCharsets.UTF_8));
            }
            return n.has("content") ? Optional.of(text(n, "content")) : Optional.empty();
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
    }

    @Override
    public List<String> listRepositoryFiles(String projectId, String ref, int maxPaths) {
        List<String> paths = new ArrayList<>();
        if (maxPaths <= 0) {
            return paths;
        }
        int page = 1;
        while (paths.size() < maxPaths) {
            ResponseEntity<String> response = restClient.get()
                    .uri(endpoint("/projects/" + encodeProject(projectId)
                            + "/repository/tree?recursive=true&per_page=100&page=" + page
                            + "&ref=" + URLEncoder.encode(ref, StandardCharsets.UTF_8).replace("+", "%20")))
                    .retrieve()
                    .toEntity(String.class);
            JsonNode array;
            try {
                array = objectMapper.readTree(response.getBody() == null ? "[]" : response.getBody());
            } catch (Exception exception) {
                throw new IllegalStateException("Invalid GitLab repository tree response", exception);
            }
            if (array.isArray()) {
                for (JsonNode entry : array) {
                    if ("blob".equals(entry.path("type").asText()) && paths.size() < maxPaths) {
                        String path = text(entry, "path");
                        if (path != null) {
                            paths.add(path);
                        }
                    }
                }
            }
            String nextPage = response.getHeaders().getFirst("X-Next-Page");
            if (nextPage == null || nextPage.isBlank()) {
                break;
            }
            try {
                page = Integer.parseInt(nextPage);
            } catch (NumberFormatException exception) {
                throw new IllegalStateException("GitLab returned an invalid repository tree page", exception);
            }
        }
        return paths;
    }

    @Override
    public String getDefaultBranch(String projectId) {
        JsonNode n = getJson("/projects/" + encodeProject(projectId));
        return text(n, "default_branch");
    }

    @Override
    public void createBranch(String projectId, String branchName, String sourceRef) {
        sendJson(restClient.post()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/repository/branches")),
                java.util.Map.of("branch", branchName, "ref", sourceRef));
    }

    @Override
    public String commitChanges(String projectId, String branchName, String commitMessage, List<FileChange> changes) {
        List<java.util.Map<String, Object>> actions = new ArrayList<>();
        for (FileChange change : changes) {
            java.util.Map<String, Object> action = new java.util.LinkedHashMap<>();
            action.put("action", change.action().name().toLowerCase());
            action.put("file_path", change.filePath());
            if (change.action() != FileChange.Action.DELETE && change.content() != null) {
                action.put("content", change.content());
            }
            actions.add(action);
        }
        java.util.Map<String, Object> body = java.util.Map.of(
                "branch", branchName,
                "commit_message", commitMessage,
                "actions", actions);
        JsonNode n = sendJson(restClient.post()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/repository/commits")), body);
        return text(n, "id");
    }

    @Override
    public MergeRequestDetails createMergeRequest(String projectId, String sourceBranch, String targetBranch,
                                                  String title, String description, List<String> labels) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("source_branch", sourceBranch);
        body.put("target_branch", targetBranch);
        body.put("title", title);
        body.put("description", description);
        if (labels != null && !labels.isEmpty()) body.put("labels", String.join(",", labels));
        JsonNode n = sendJson(restClient.post()
                        .uri(endpoint("/projects/" + encodeProject(projectId) + "/merge_requests")), body);
        String iid = text(n, "iid");
        return getMergeRequest(projectId, iid);
    }

    @Override
    public boolean hasOpenIssueFixMergeRequest(String projectId, String branchPrefix) {
        if (branchPrefix == null || branchPrefix.isBlank()) {
            throw new IllegalArgumentException("Issue-fix branch prefix must not be blank");
        }
        int page = 1;
        while (true) {
            ResponseEntity<String> response = restClient.get()
                    .uri(endpoint("/projects/" + encodeProject(projectId)
                            + "/merge_requests?state=opened&per_page=100&page=" + page))
                    .retrieve()
                    .toEntity(String.class);
            JsonNode array;
            try {
                array = objectMapper.readTree(response.getBody() == null ? "[]" : response.getBody());
            } catch (Exception exception) {
                throw new IllegalStateException("Invalid GitLab merge request list response", exception);
            }
            if (array.isArray() && containsOpenIssueBranch(array, branchPrefix)) {
                return true;
            }
            String nextPage = response.getHeaders().getFirst("X-Next-Page");
            if (nextPage == null || nextPage.isBlank()) {
                return false;
            }
            try {
                page = Integer.parseInt(nextPage);
            } catch (NumberFormatException exception) {
                throw new IllegalStateException("GitLab returned an invalid merge request page", exception);
            }
        }
    }

    @Override
    public boolean hasOpenMergeRequestTargeting(String projectId, String targetBranch, String sourceBranchPrefix) {
        if (targetBranch == null || targetBranch.isBlank() || sourceBranchPrefix == null) {
            return false;
        }
        int page = 1;
        while (true) {
            ResponseEntity<String> response = restClient.get()
                    .uri(endpoint("/projects/" + encodeProject(projectId)
                            + "/merge_requests?state=opened&target_branch=" + encodePathSegment(targetBranch)
                            + "&per_page=100&page=" + page))
                    .retrieve()
                    .toEntity(String.class);
            JsonNode array;
            try {
                array = objectMapper.readTree(response.getBody() == null ? "[]" : response.getBody());
            } catch (Exception exception) {
                throw new IllegalStateException("Invalid GitLab merge request list response", exception);
            }
            if (array.isArray() && containsOpenIssueBranch(array, sourceBranchPrefix)) {
                return true;
            }
            String nextPage = response.getHeaders().getFirst("X-Next-Page");
            if (nextPage == null || nextPage.isBlank()) {
                return false;
            }
            try {
                page = Integer.parseInt(nextPage);
            } catch (NumberFormatException exception) {
                throw new IllegalStateException("GitLab returned an invalid merge request page", exception);
            }
        }
    }

    private static boolean containsOpenIssueBranch(JsonNode mergeRequests, String branchPrefix) {
        for (JsonNode mergeRequest : mergeRequests) {
            if ("opened".equals(mergeRequest.path("state").asText())
                    && mergeRequest.path("source_branch").asText().startsWith(branchPrefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String getPipelineJobLog(String projectId, String jobId) {
        return restClient.get()
                .uri(endpoint("/projects/" + encodeProject(projectId) + "/jobs/" + jobId + "/trace"))
                .retrieve()
                .body(String.class);
    }

    @Override
    public List<String> getFailedJobIdsForPipeline(String projectId, String pipelineId) {
        JsonNode array = getJsonPaged("/projects/" + encodeProject(projectId)
                + "/pipelines/" + pipelineId + "/jobs?scope[]=failed");
        List<String> ids = new ArrayList<>();
        if (array.isArray()) {
            for (JsonNode job : array) {
                if (job.path("status").asText().equals("failed")) {
                    ids.add(text(job, "id"));
                }
            }
        }
        return ids;
    }

    @Override
    public Optional<PipelineEvidence> getPipelineEvidence(String projectId, String pipelineId) {
        String base = "/projects/" + encodeProject(projectId) + "/pipelines/" + encodePathSegment(pipelineId);
        JsonNode pipeline;
        try {
            pipeline = getJson(base);
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
        if (pipeline == null || pipeline.isMissingNode() || pipeline.isNull()) {
            return Optional.empty();
        }
        Optional<PipelineEvidence.TestSummary> tests = Optional.empty();
        try {
            JsonNode total = getJson(base + "/test_report_summary").path("total");
            if (total.isObject()) {
                tests = Optional.of(new PipelineEvidence.TestSummary(total.path("count").asInt(0),
                        total.path("success").asInt(0), total.path("failed").asInt(0),
                        total.path("skipped").asInt(0), total.path("error").asInt(0)));
            }
        } catch (HttpClientErrorException e) {
            // No test report for this pipeline or the project's GitLab does not offer one.
        }
        List<PipelineEvidence.Job> jobs = new ArrayList<>();
        JsonNode jobArray = getJson(base + "/jobs?per_page=100");
        if (jobArray.isArray()) {
            for (JsonNode job : jobArray) {
                jobs.add(new PipelineEvidence.Job(text(job, "name"), text(job, "status"),
                        job.path("allow_failure").asBoolean(false)));
            }
        }
        return Optional.of(new PipelineEvidence(pipelineId, text(pipeline, "status"), text(pipeline, "web_url"),
                tests, jobs));
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        return value.isTextual() ? value.textValue() : value.asText();
    }

    private static List<String> stringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(value -> values.add(value.asText()));
        }
        return values;
    }
}
