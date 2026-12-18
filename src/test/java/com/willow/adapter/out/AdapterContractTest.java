package com.willow.adapter.out;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.adapter.out.model.ModelRouter;
import com.willow.adapter.out.model.ModelRoutingProperties;
import com.willow.adapter.out.scm.GitLabAdapter;
import com.willow.adapter.out.tracker.JiraAdapter;
import com.willow.domain.model.FileChange;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.PromptRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdapterContractTest {

    private HttpServer server;
    private String baseUrl;
    private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private boolean paginateMergeRequestList;

    @BeforeEach
    void startHttpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getRawPath();
            if (exchange.getRequestURI().getRawQuery() != null) {
                path += "?" + exchange.getRequestURI().getRawQuery();
            }
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new CapturedRequest(exchange.getRequestMethod(), path, requestBody,
                    exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN"),
                    exchange.getRequestHeaders().getFirst("Authorization")));
            String body = responseFor(exchange.getRequestMethod(), path);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type",
                    path.endsWith("/trace") ? "text/plain" : "application/json");
            if (paginateMergeRequestList && path.endsWith("page=1")) {
                exchange.getResponseHeaders().set("X-Next-Page", "2");
            }
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopHttpServer() {
        server.stop(0);
    }

    @Test
    void gitLabAdapterMapsPortOperationsToRestContracts() throws Exception {
        GitLabAdapter adapter = new GitLabAdapter(baseUrl + "/api/v4", "test-token");

        var issue = adapter.getIssue("group/project", "4");
        adapter.updateIssueLabels("group/project", "4", List.of("new-label"), List.of("old-label"));
        adapter.postIssueComment("group/project", "4", "issue note");
        var mr = adapter.getMergeRequest("group/project", "9");
        var diffs = adapter.getMergeRequestDiffs("group/project", "9");
        var commits = adapter.getMergeRequestCommitMessages("group/project", "9");
        var discussions = adapter.getMergeRequestDiscussions("group/project", "9");
        adapter.updateMergeRequest("group/project", "9", "updated", List.of("risk::high"), List.of("risk::low"));
        adapter.postMergeRequestComment("group/project", "9", "mr note");
        adapter.updateMergeRequestComment("group/project", "9", "note-1", "updated mr note");
        adapter.postInlineDiffComment("group/project", "9", "head", "base", "start",
                "src/Main.java", 12, "inline note");
        adapter.replyToDiscussion("group/project", "9", "discussion-1", "reply");
        assertThat(adapter.getFileContent("group/project", "src/Main.java", "main"))
                .contains("class Main {}");
        assertThat(adapter.getDefaultBranch("group/project")).isEqualTo("main");
        assertThat(adapter.hasOpenIssueFixMergeRequest("group/project", "willow/issue-4-")).isTrue();
        assertThat(adapter.findOpenMergeRequestIidBySourceBranch(
                "group/project", "willow/pipeline-fix-7-700")).contains("12");
        adapter.createBranch("group/project", "willow/fix", "main");
        assertThat(adapter.commitChanges("group/project", "willow/fix", "fix",
                List.of(new FileChange("src/Main.java", FileChange.Action.UPDATE, "class Main {}"))))
                .isEqualTo("commit-sha");
        assertThat(adapter.createMergeRequest("group/project", "willow/fix", "main",
                "Fix", "description", List.of("willow::automated")).iid()).isEqualTo("9");
        assertThat(adapter.getPipelineJobLog("group/project", "77")).isEqualTo("job output");
        assertThat(adapter.getFailedJobIdsForPipeline("group/project", "88")).containsExactly("77");

        assertThat(issue.labels()).containsExactly("existing");
        assertThat(mr.headSha()).isEqualTo("head");
        assertThat(mr.startSha()).isEqualTo("start");
        assertThat(diffs).singleElement().satisfies(diff -> {
            assertThat(diff.additions()).isEqualTo(1);
            assertThat(diff.deletions()).isEqualTo(1);
        });
        assertThat(commits).containsExactly("commit subject");
        assertThat(discussions).singleElement().satisfies(discussion -> {
            assertThat(discussion.discussionId()).isEqualTo("discussion-1");
            assertThat(discussion.newLine()).isEqualTo(12);
        });

        assertThat(requests).allSatisfy(request -> assertThat(request.privateToken()).isEqualTo("test-token"));
        assertThat(request("PUT", "/api/v4/projects/group%2Fproject/issues/4").body())
                .contains("\"add_labels\":\"new-label\"", "\"remove_labels\":\"old-label\"");
        assertThat(request("POST", "/api/v4/projects/group%2Fproject/merge_requests/9/discussions").body())
                .contains("\"position_type\":\"text\"", "\"new_line\":12",
                        "\"head_sha\":\"head\"", "\"start_sha\":\"start\"");
        assertThat(request("POST", "/api/v4/projects/group%2Fproject/repository/commits").body())
                .contains("\"action\":\"update\"", "\"file_path\":\"src/Main.java\"");
        assertThat(request("PUT", "/api/v4/projects/group%2Fproject/merge_requests/9/notes/note-1").body())
                .contains("\"body\":\"updated mr note\"");
    }

    @Test
    void gitLabAdapterRemovesQuotesFromDotEnvConfigurationValues() {
        GitLabAdapter adapter = new GitLabAdapter(
                "\"" + baseUrl + "/api/v4\"", "\"quoted-token\"");

        adapter.getIssue("group/project", "4");

        assertThat(request("GET", "/api/v4/projects/group%2Fproject/issues/4").privateToken())
                .isEqualTo("quoted-token");
    }

    @Test
    void issueFixMergeRequestLookupFollowsGitLabPagination() {
        paginateMergeRequestList = true;
        GitLabAdapter adapter = new GitLabAdapter(baseUrl + "/api/v4", "test-token");

        assertThat(adapter.hasOpenIssueFixMergeRequest("group/project", "willow/issue-4-")).isTrue();

        assertThat(request("GET", "/api/v4/projects/group%2Fproject/merge_requests?state=opened&per_page=100&page=1"))
                .isNotNull();
        assertThat(request("GET", "/api/v4/projects/group%2Fproject/merge_requests?state=opened&per_page=100&page=2"))
                .isNotNull();
    }

    @Test
    void repositoryFileListingReturnsFilesOnlyAndStopsAtTheRequestedLimit() {
        GitLabAdapter adapter = new GitLabAdapter(baseUrl + "/api/v4", "test-token");

        assertThat(adapter.listRepositoryFiles("group/project", "main", 100))
                .containsExactly("pom.xml", "src/Main.java", "src/util/Text.java");
        assertThat(adapter.listRepositoryFiles("group/project", "main", 2))
                .containsExactly("pom.xml", "src/Main.java");
        assertThat(adapter.listRepositoryFiles("group/project", "main", 0)).isEmpty();

        assertThat(request("GET", "/api/v4/projects/group%2Fproject/repository/tree"
                + "?recursive=true&per_page=100&page=1&ref=main")).isNotNull();
    }

    @Test
    void pipelineMergeRequestLookupUsesTheEncodedSourceBranch() {
        GitLabAdapter adapter = new GitLabAdapter(baseUrl + "/api/v4", "test-token");

        assertThat(adapter.findOpenMergeRequestIidBySourceBranch(
                "group/project", "willow/pipeline-fix-7-700")).contains("12");

        assertThat(request("GET", "/api/v4/projects/group%2Fproject/merge_requests"
                + "?state=opened&source_branch=willow%2Fpipeline-fix-7-700&per_page=100")).isNotNull();
    }

    @Test
    void jiraAdapterReadsAdfAndPerformsLinkAndConfiguredTransition() {
        JiraAdapter adapter = new JiraAdapter(
                RestClient.builder().baseUrl(baseUrl + "/jira").build(),
                objectMapper, true, baseUrl + "/jira", "customfield_criteria");

        var workItem = adapter.findWorkItemByKey("ABC-42").orElseThrow();
        adapter.linkMergeRequest("ABC-42", "https://gitlab.example/mr/9", "Fix");
        adapter.transitionStatusIfConfigured("ABC-42", "In Progress");

        assertThat(adapter.isEnabled()).isTrue();
        assertThat(adapter.extractWorkItemKey("See abc-3 and ABC-42")).contains("ABC-42");
        assertThat(workItem.title()).isEqualTo("Example issue");
        assertThat(workItem.description()).isEqualTo("Description text");
        assertThat(workItem.acceptanceCriteria()).isEqualTo("Ready criteria");
        assertThat(workItem.webUrl()).endsWith("/browse/ABC-42");
        assertThat(request("GET", "/jira/rest/api/3/issue/ABC-42").authorization()).isNull();
        assertThat(request("POST", "/jira/rest/api/3/issue/ABC-42/comment").body())
                .contains("https://gitlab.example/mr/9", "Fix");
        assertThat(request("POST", "/jira/rest/api/3/issue/ABC-42/transitions").body())
                .contains("\"id\":\"31\"");
    }

    @Test
    void modelAdaptersAccountForCostAndRouteCallsByConfiguredProvider() {
        ModelRouter router = new ModelRouter(modelProperties(baseUrl + "/v1"), objectMapper);

        var review = new PromptRequest(UseCaseType.MR_REVIEW, "system", "review", true, 200, 0.1);
        var summary = new PromptRequest(
                UseCaseType.MR_REVIEW, "system", "summary", false, 200, 0.1, "summary");
        var triage = new PromptRequest(UseCaseType.TRIAGE, "system", "triage", true, 80, 0.0);
        var fixing = new PromptRequest(UseCaseType.ISSUE_FIX, "system", "fix", true, 200, 0.1);
        var budget = new RunBudgetContext(10_000, 1.0);
        ModelResponse[] responses = new ModelResponse[4];
        ScopedValue.where(RunBudgetContext.CURRENT, budget).run(() -> {
            responses[0] = router.complete(review);
            responses[1] = router.complete(summary);
            responses[2] = router.complete(triage);
            responses[3] = router.complete(fixing);
        });

        assertThat(responses[0].content()).isEqualTo("{\"ok\":true}");
        assertThat(responses[0].estimatedCostEur()).isCloseTo(0.0046,
                org.assertj.core.data.Offset.offset(1e-10));
        assertThat(responses[0].inputTokens()).isEqualTo(2_000);
        assertThat(responses[0].outputTokens()).isEqualTo(1_000);
        assertThat(responses[0].providerName()).isEqualTo("corporate-gateway");
        assertThat(responses[1].estimatedCostEur()).isZero();
        assertThat(responses[1].providerName()).isEqualTo("local-ollama");
        assertThat(responses[2].estimatedCostEur()).isZero();
        assertThat(responses[2].providerName()).isEqualTo("local-ollama");
        assertThat(responses[3].modelName()).isEqualTo("strong-coding-model");
        assertThat(responses[3].estimatedCostEur()).isCloseTo(0.0194,
                org.assertj.core.data.Offset.offset(1e-10));
        assertThat(budget.tokensInput()).isEqualTo(4_200);
        assertThat(budget.tokensOutput()).isEqualTo(2_100);
        assertThat(budget.costEur()).isCloseTo(0.024, org.assertj.core.data.Offset.offset(1e-10));
        assertThat(request("POST", "/v1/chat/completions").body())
                .contains("\"response_format\":{\"type\":\"json_object\"}", "\"max_tokens\":200");
        assertThat(requests).anySatisfy(captured -> {
            assertThat(captured.path()).isEqualTo("/ollama/api/chat");
            assertThat(captured.body()).contains("\"format\":\"json\"", "\"num_predict\":80");
        });
        assertThat(requests).anySatisfy(captured ->
                assertThat(captured.path()).isEqualTo("/ollama/api/chat")
                        .as("summary route uses local provider, not the review gateway"));
        assertThat(requests).anySatisfy(captured -> {
            assertThat(captured.path()).isEqualTo("/ollama/api/chat");
            assertThat(captured.body()).contains("\"content\":\"summary\"");
        });
        assertThat(requests).anySatisfy(captured ->
                assertThat(captured.body()).contains("\"model\":\"strong-coding-model\""));

        assertThatThrownBy(() -> router.route("unconfigured", review))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No model route configured");
    }

    @Test
    void modelAdaptersRejectCallsWhenExistingRunBudgetIsExhausted() {
        ModelRouter router = new ModelRouter(modelProperties(baseUrl + "/v1"), objectMapper);
        RunBudgetContext budget = new RunBudgetContext(1, 1.0);
        budget.recordUsage("prior", 1, 0, 0.0);

        assertThatThrownBy(() -> ScopedValue.where(RunBudgetContext.CURRENT, budget)
                .call(() -> router.complete(new PromptRequest(
                        UseCaseType.MR_REVIEW, "system", "prompt", false, 10, 0.0))))
                .isInstanceOf(com.willow.domain.model.BudgetExceededException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void modelRouterCapsOutputToRemainingTokensAndStopsOnProviderOverrun() {
        ModelRouter router = new ModelRouter(modelProperties(baseUrl + "/v1"), objectMapper);
        RunBudgetContext budget = new RunBudgetContext(2_500, 1.0);
        budget.recordUsage("prior", 2_000, 0, 0.0);

        assertThatThrownBy(() -> ScopedValue.where(RunBudgetContext.CURRENT, budget)
                .call(() -> router.complete(new PromptRequest(
                        UseCaseType.MR_REVIEW, "system", "prompt", false, 800, 0.0))))
                .isInstanceOf(com.willow.domain.model.BudgetExceededException.class)
                .hasMessageContaining("Token budget exceeded");

        assertThat(request("POST", "/v1/chat/completions").body()).contains("\"max_tokens\":500");
        assertThat(budget.totalTokens()).isEqualTo(5_000);
    }

    @Test
    void openAiCompatibleAdapterRejectsResponsesWithoutUsageMetrics() {
        ModelRouter router = new ModelRouter(modelProperties(baseUrl + "/v1-no-usage"), objectMapper);

        assertThatThrownBy(() -> router.complete(new PromptRequest(
                UseCaseType.MR_REVIEW, "system", "prompt", false, 10, 0.0)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid OpenAI-compatible model response");
    }

    @Test
    void openAiCompatibleAdapterJoinsTextPartsSkipsReasoningAndBillsHiddenTokens() {
        ModelRouter router = new ModelRouter(modelProperties(baseUrl + "/v1-parts"), objectMapper);
        var budget = new RunBudgetContext(10_000, 1.0);

        ModelResponse response = ScopedValue.where(RunBudgetContext.CURRENT, budget).call(() -> router.complete(
                new PromptRequest(UseCaseType.ISSUE_FIX, "system", "fix", true, 200, 0.1)));

        assertThat(response.content()).isEqualTo("{\"ok\":true}");
        // 500 tokens are in total_tokens but not in completion_tokens: hidden reasoning, billed as output.
        assertThat(response.outputTokens()).isEqualTo(520);
        assertThat(budget.tokensOutput()).isEqualTo(520);
        assertThat(request("POST", "/v1-parts/chat/completions").body()).contains("\"reasoning_effort\":\"low\"");
    }

    @Test
    void jsonAnswerCutOffAtTheOutputLimitIsRejectedWithTheReason() {
        ModelRouter router = new ModelRouter(modelProperties(baseUrl + "/v1-length"), objectMapper);
        var budget = new RunBudgetContext(10_000, 1.0);

        assertThatThrownBy(() -> ScopedValue.where(RunBudgetContext.CURRENT, budget).call(() -> router.complete(
                new PromptRequest(UseCaseType.ISSUE_FIX, "system", "fix", true, 300, 0.1))))
                .isInstanceOf(com.willow.domain.model.ModelOutputRejectedException.class)
                .hasMessageContaining("output limit of 300 tokens")
                .hasMessageContaining("250 of 300 output tokens went to hidden reasoning")
                .hasMessageContaining("route 'fixing'");
        assertThat(budget.tokensOutput()).isEqualTo(300);
        assertThat(request("POST", "/v1-length/chat/completions").body()).contains("\"reasoning_effort\":\"low\"");
    }

    @Test
    void reasoningAllowanceRaisesTheProviderLimitButNotBeyondTheRemainingBudget() {
        var route = new ModelRoutingProperties.Route("corporate-gateway", "m", 0, 0, "low", 1_000);
        var props = new ModelRoutingProperties(
                Map.of("corporate-gateway", new ModelRoutingProperties.Provider(
                        "openai-compatible", baseUrl + "/v1", "")),
                Map.of("fixing", route));
        ModelRouter router = new ModelRouter(props, objectMapper);
        var request = new PromptRequest(UseCaseType.ISSUE_FIX, "system", "fix", true, 200, 0.1);

        ScopedValue.where(RunBudgetContext.CURRENT, new RunBudgetContext(10_000, 1.0))
                .run(() -> router.complete(request));
        assertThat(request("POST", "/v1/chat/completions").body()).contains("\"max_tokens\":1200");

        requests.clear();
        ScopedValue.where(RunBudgetContext.CURRENT, new RunBudgetContext(5_000, 1.0))
                .run(() -> router.complete(request));
        assertThat(request("POST", "/v1/chat/completions").body()).contains("\"max_tokens\":1200");

        requests.clear();
        var tight = new RunBudgetContext(2_500, 1.0);
        tight.recordUsage("prior", 1_500, 0, 0.0);
        // The stubbed answer itself uses 3000 tokens, so this call overruns the tight budget afterwards.
        assertThatThrownBy(() -> ScopedValue.where(RunBudgetContext.CURRENT, tight)
                .run(() -> router.complete(request)))
                .isInstanceOf(com.willow.domain.model.BudgetExceededException.class);
        assertThat(request("POST", "/v1/chat/completions").body()).contains("\"max_tokens\":1000");
    }

    @Test
    void modelRouteRejectsAnUnknownReasoningEffort() {
        assertThatThrownBy(() -> new ModelRoutingProperties.Route("corporate-gateway", "m", 0, 0, "extreme", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reasoningEffort");
    }

    private ModelRoutingProperties modelProperties(String openAiBaseUrl) {
        return new ModelRoutingProperties(
                Map.of(
                        "corporate-gateway", new ModelRoutingProperties.Provider(
                                "openai-compatible", openAiBaseUrl, ""),
                        "local-ollama", new ModelRoutingProperties.Provider(
                                "ollama", baseUrl + "/ollama", "none")),
                Map.of(
                        "triage", new ModelRoutingProperties.Route("local-ollama", "local-model", 0, 0, null, null),
                        "review-standard", new ModelRoutingProperties.Route(
                                "corporate-gateway", "coding-model", 0.0009, 0.0028, null, null),
                        "summary", new ModelRoutingProperties.Route(
                                "local-ollama", "local-model", 0, 0, null, null),
                        "fixing", new ModelRoutingProperties.Route(
                                "corporate-gateway", "strong-coding-model", 0.0028, 0.0138, "low", null)));
    }

    private CapturedRequest request(String method, String path) {
        return requests.stream()
                .filter(request -> request.method().equals(method) && request.path().equals(path))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing request " + method + " " + path));
    }

    private String responseFor(String method, String path) {
        if (path.endsWith("/issues/4") && method.equals("GET")) {
            return """
                    {"id":10,"iid":4,"title":"Issue title","description":"Details",
                     "author":{"username":"alice"},"labels":["existing"],"state":"opened","web_url":"https://gitlab/4"}
                    """;
        }
        if (path.endsWith("/merge_requests/9") && method.equals("GET")) {
            return mergeRequestJson();
        }
        if (path.endsWith("/merge_requests?state=opened&source_branch=willow%2Fpipeline-fix-7-700&per_page=100")) {
            return "[{\"iid\":12,\"state\":\"opened\",\"source_branch\":\"willow/pipeline-fix-7-700\"}]";
        }
        if (path.endsWith("/merge_requests?state=opened&per_page=100&page=1")
                && paginateMergeRequestList) {
            return "[]";
        }
        if (path.endsWith("/merge_requests?state=opened&per_page=100&page=2")) {
            return "[{\"state\":\"opened\",\"source_branch\":\"willow/issue-4-abc\"}]";
        }
        if (path.endsWith("/merge_requests?state=opened&per_page=100&page=1")) {
            return "[{\"state\":\"opened\",\"source_branch\":\"willow/issue-4-abc\"}]";
        }
        if (path.endsWith("/merge_requests") && method.equals("POST")) return "{\"iid\":9}";
        if (path.endsWith("/merge_requests/9/diffs")) {
            return """
                    [{"old_path":"src/Main.java","new_path":"src/Main.java","new_file":false,
                      "deleted_file":false,"renamed_file":false,"diff":"@@ -1 +1 @@\\n-old\\n+new"}]
                    """;
        }
        if (path.endsWith("/merge_requests/9/commits")) return "[{\"message\":\"commit subject\"}]";
        if (path.endsWith("/merge_requests/9/discussions")) {
            return """
                    [{"id":"discussion-1","notes":[{"id":2,"body":"Review note","author":{"username":"bob"},
                      "position":{"new_path":"src/Main.java","new_line":12},"resolved":false}]}]
                    """;
        }
        if (path.contains("/repository/tree?")) {
            return """
                    [{"path":"pom.xml","type":"blob"},{"path":"src","type":"tree"},
                     {"path":"src/Main.java","type":"blob"},{"path":"src/util/Text.java","type":"blob"}]
                    """;
        }
        if (path.contains("/repository/files/")) {
            return "{\"encoding\":\"base64\",\"content\":\""
                    + Base64.getEncoder().encodeToString("class Main {}".getBytes(StandardCharsets.UTF_8)) + "\"}";
        }
        if (path.endsWith("/projects/group%2Fproject")) return "{\"default_branch\":\"main\"}";
        if (path.endsWith("/repository/commits")) return "{\"id\":\"commit-sha\"}";
        if (path.endsWith("/jobs/77/trace")) return "job output";
        if (path.endsWith("/pipelines/88/jobs?scope[]=failed")) return "[{\"id\":77,\"status\":\"failed\"}]";
        if (path.equals("/jira/rest/api/3/issue/ABC-42")) {
            return """
                    {"key":"ABC-42","fields":{"summary":"Example issue",
                     "description":{"type":"doc","content":[{"type":"paragraph","content":[{"type":"text","text":"Description text"}]}]},
                     "customfield_criteria":{"type":"doc","content":[{"type":"paragraph","content":[{"type":"text","text":"Ready criteria"}]}]},
                     "status":{"name":"Open"}}}
                    """;
        }
        if (path.equals("/jira/rest/api/3/issue/ABC-42/transitions") && method.equals("GET")) {
            return "{\"transitions\":[{\"id\":\"31\",\"name\":\"In Progress\"}]}";
        }
        if (path.equals("/v1/chat/completions")) {
            return """
                    {"choices":[{"message":{"content":"{\\"ok\\":true}"}}],
                     "usage":{"prompt_tokens":2000,"completion_tokens":1000}}
                    """;
        }
        if (path.equals("/v1-parts/chat/completions")) {
            return """
                    {"choices":[{"finish_reason":"stop","message":{"content":[
                      {"type":"reasoning","text":"thinking about it"},
                      {"type":"text","thought":true,"text":"more thinking"},
                      {"type":"text","text":"{\\"ok\\":"},{"type":"text","text":"true}"}]}}],
                     "usage":{"prompt_tokens":100,"completion_tokens":20,"total_tokens":620}}
                    """;
        }
        if (path.equals("/v1-length/chat/completions")) {
            return """
                    {"choices":[{"finish_reason":"length","message":{"content":"{\\"changes\\":[{\\"fil"}}],
                     "usage":{"prompt_tokens":100,"completion_tokens":300,
                              "completion_tokens_details":{"reasoning_tokens":250}}}
                    """;
        }
        if (path.equals("/v1-no-usage/chat/completions")) {
            return "{\"choices\":[{\"message\":{\"content\":\"no usage\"}}]}";
        }
        if (path.equals("/ollama/api/chat")) {
            return """
                    {"message":{"content":"local result"},"prompt_eval_count":100,"eval_count":50}
                    """;
        }
        return "{}";
    }

    private String mergeRequestJson() {
        return """
                {"id":9,"iid":9,"title":"MR title","description":"MR description",
                 "source_branch":"feature","target_branch":"main","diff_refs":{"head_sha":"head","base_sha":"base","start_sha":"start"},
                 "draft":false,"author":{"username":"alice"},"labels":["risk::low"],
                 "state":"opened","web_url":"https://gitlab/mr/9"}
                """;
    }

    private record CapturedRequest(String method, String path, String body,
                                   String privateToken, String authorization) {
    }
}
