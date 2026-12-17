package com.willow;

import com.sun.net.httpserver.HttpServer;
import com.willow.adapter.in.web.DashboardTaskService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** From a GitLab webhook to the dashboard: overview, one MR's cost and steps, and task search. */
@SpringBootTest(properties = {
        "willow.security.gitlab-webhook-secret=test-secret",
        "willow.security.bot-username=willow-bot",
        "willow.jira.enabled=false",
        "willow.observability.otlp.enabled=false",
        "willow.models.routing.review-standard.costEurPer1kIn=0.001",
        "willow.models.routing.review-standard.costEurPer1kOut=0.002"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DashboardDrillDownTest {

    @TempDir
    static Path tempDir;

    private static final HttpServer STUB = startStub();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String stubUrl = "http://localhost:" + STUB.getAddress().getPort();
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDir.resolve("drill.db").toAbsolutePath()
                + "?journal_mode=WAL&busy_timeout=5000&foreign_keys=ON");
        registry.add("willow.gitlab.base-url", () -> stubUrl + "/api/v4");
        registry.add("willow.models.providers.local-ollama.base-url", () -> stubUrl);
        registry.add("willow.security.temp-workspace-root", () -> tempDir.resolve("scans").toString());
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
    }

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private DashboardTaskService taskService;

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Test
    void overviewLeadsToOneMergeRequestsCostAndSteps() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).build();
        mockMvc.perform(post("/api/webhooks/gitlab")
                        .header("X-Gitlab-Token", "test-secret")
                        .header("X-Gitlab-Event", "Merge Request Hook")
                        .header("X-Gitlab-Event-UUID", "drill-down-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"project":{"id":42,"path_with_namespace":"shop/checkout",
                                            "web_url":"https://gitlab.example.com/shop/checkout"},
                                 "user":{"username":"dev"},
                                 "object_attributes":{"iid":5,"action":"open","last_commit":{"id":"abc123"}}}
                                """))
                .andExpect(status().isAccepted());
        awaitRuns(2); // MR review and security check

        String overview = page(mockMvc, "/dashboard");
        String drillDown = "/dashboard/item?projectId=42&type=mr&iid=5";
        assertThat(overview).contains("MRs reviewed", drillDown.replace("&", "&amp;"));

        assertThat(page(mockMvc, drillDown)).contains(
                "MR !5",
                "https://gitlab.example.com/shop/checkout/-/merge_requests/5",
                "ScmPort.getMergeRequestDiffs",
                "ModelPort.complete");

        DashboardTaskService.Item item = taskService.item("42", "mr", "5").orElseThrow();
        DashboardTaskService.Run review = item.runs().stream()
                .filter(run -> "MR_REVIEW".equals(run.task().useCase()))
                .findFirst().orElseThrow();
        assertThat(review.task().status()).isEqualTo("COMPLETED");
        assertThat(review.task().costEur()).isPositive();
        assertThat(review.steps().stream().mapToDouble(step -> step.costEur()).sum())
                .isCloseTo(review.task().costEur(), org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void tasksCanBeSearchedByProjectIssueAndMergeRequest() throws Exception {
        insertTask("s1", "900", "team/alpha", "TRIAGE", "ISSUE", "7");
        insertTask("s2", "900", "team/alpha", "MR_REVIEW", "MERGE_REQUEST", "7");
        insertTask("s3", "901", "team/beta", "TRIAGE", "ISSUE", "7");

        assertThat(taskService.search("900", null, null, 1).total()).isEqualTo(2);
        assertThat(taskService.search("TEAM/BETA", null, null, 1).tasks())
                .extracting(task -> task.id()).containsExactly("s3");
        assertThat(taskService.search("team/alpha", "#7", null, 1).tasks())
                .extracting(task -> task.id()).containsExactly("s1");
        assertThat(taskService.search("900", null, "!7", 1).tasks())
                .extracting(task -> task.id()).containsExactly("s2");
        assertThat(taskService.search("900", "7", "7", 1).total()).isEqualTo(2);
        assertThat(taskService.search("no-such-project", null, null, 1).tasks()).isEmpty();

        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).build();
        assertThat(page(mockMvc, "/dashboard/tasks?project=team&issue=7"))
                .contains("2 task(s)", "Issue #7", "team/alpha", "team/beta");
        mockMvc.perform(get("/dashboard/item?projectId=900&type=mr&iid=999")).andExpect(status().isNotFound());
    }

    private static String page(MockMvc mockMvc, String url) throws Exception {
        return mockMvc.perform(get(url)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void insertTask(String id, String projectId, String path, String useCase, String type, String iid) {
        jdbcClient.sql("""
                        INSERT INTO kpi_logs (id, project_id, project_path, use_case, target_type, target_iid, status)
                        VALUES (?, ?, ?, ?, ?, ?, 'COMPLETED')
                        """)
                .params(id, projectId, path, useCase, type, iid)
                .update();
    }

    private void awaitRuns(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (jdbcClient.sql("SELECT COUNT(*) FROM kpi_logs WHERE project_id = '42'")
                    .query(Integer.class).single() >= expected) {
                Thread.sleep(200); // steps are written right after their run row
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Webhook runs did not finish");
    }

    /** Stands in for both GitLab and Ollama. */
    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getPath();
                int code = 200;
                String body = "{}";
                if (path.equals("/api/chat")) {
                    body = "{\"message\":{\"content\":\"[]\"},\"prompt_eval_count\":100,\"eval_count\":20}";
                } else if (path.endsWith("/merge_requests/5")) {
                    body = """
                            {"id":1,"iid":5,"title":"Add checkout","description":"","source_branch":"feature",
                             "target_branch":"main","sha":"abc123","draft":false,"labels":[],"state":"opened",
                             "author":{"username":"dev"},"diff_refs":{"base_sha":"base","head_sha":"abc123",
                             "start_sha":"base"}}
                            """;
                } else if (path.endsWith("/diffs")) {
                    body = """
                            [{"old_path":"src/App.java","new_path":"src/App.java","diff":"@@ -1 +1,2 @@\\n+int a;"}]
                            """;
                } else if (path.contains("/repository/files/")) {
                    code = 404;
                } else if (exchange.getRequestMethod().equals("GET")
                        && (path.endsWith("/notes") || path.endsWith("/discussions") || path.endsWith("/commits"))) {
                    body = "[]";
                } else if (path.endsWith("/projects/42")) {
                    body = "{\"default_branch\":\"main\"}";
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(code, bytes.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
