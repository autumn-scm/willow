package com.willow.adapter.in;

import com.willow.WillowApplication;
import com.willow.adapter.in.worker.AtomicTaskDispatcher;
import com.willow.adapter.in.web.WebhookController;
import com.willow.application.service.WebhookTask;
import com.willow.application.service.WebhookTaskHandler;
import com.willow.domain.port.out.TrackerPort;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
@SpringBootTest(
        classes = WillowApplication.class,
        properties = {
                "willow.security.gitlab-webhook-secret=test-webhook-secret",
                "willow.budgets.default-max-cost-eur-per-job=0",
                "willow.budgets.default-max-duration-per-job=2s",
                "willow.budgets.issue-fix.max-tokens-per-job=90000",
                "willow.budgets.issue-fix.max-cost-eur-per-job=1.5",
                "willow.budgets.issue-fix.max-duration-per-job=10m",
                "willow.observability.otlp.enabled=false"
        })
@Import({
        WebhookIntakeTest.HandlerConfiguration.class,
        WebhookIntakeTest.HandlerConfiguration.TraceConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookIntakeTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void sqliteProperties(DynamicPropertyRegistry registry) {
        Path dbFile = tempDir.resolve("webhook-test.db");
        registry.add("spring.datasource.url",
                () -> "jdbc:sqlite:" + dbFile.toAbsolutePath()
                        + "?journal_mode=WAL&busy_timeout=5000&foreign_keys=ON");
    }

    @Autowired
    private WebhookController webhookController;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private AtomicTaskDispatcher dispatcher;

    @Autowired
    private BlockingQueue<WebhookTask> handledTasks;

    @Autowired
    private InMemorySpanExporter spanExporter;

    @Autowired
    private TrackerPort trackerPort;

    @BeforeEach
    void clearTasks() {
        handledTasks.clear();
        spanExporter.reset();
    }

    @Test
    void checksWebhookTokenAndRejectsMalformedJson() {
        assertThat(postWebhook("wrong", "Issue Hook", null, issuePayload()).getStatusCode().value())
                .isEqualTo(401);
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", null, "{").getStatusCode().value())
                .isEqualTo(400);
    }

    @Test
    void createsAnOpenTelemetrySpanForOutboundToolCalls() {
        trackerPort.isEnabled();

        assertThat(spanExporter.getFinishedSpanItems()).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("willow.tool.isEnabled");
            assertThat(span.getAttributes().get(AttributeKey.stringKey("willow.port")))
                    .isEqualTo("TrackerPort");
        });
    }

    @Test
    void blocksDuplicateDeliveryAndUsesBodyDigestWhenDeliveryIdIsMissing() throws Exception {
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", "issue-delivery-1", issuePayload())
                .getStatusCode().value()).isEqualTo(202);

        assertThat(postWebhook("test-webhook-secret", "Issue Hook", "issue-delivery-1", issuePayload())
                .getStatusCode().value()).isEqualTo(200);

        WebhookTask task = handledTasks.poll(3, TimeUnit.SECONDS);
        assertThat(task).isNotNull();
        assertThat(task.useCase()).isEqualTo(UseCaseType.TRIAGE);
        assertThat(handledTasks).isEmpty();

        String fallbackPayload = issuePayload().replace("\"iid\": \"7\"", "\"iid\": \"8\"");
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", null, fallbackPayload)
                .getStatusCode().value()).isEqualTo(202);
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", null, fallbackPayload)
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void semanticKeysSuppressRepeatedMrWorkAcrossDistinctDeliveries() throws Exception {
        String payload = """
                {
                  "project": {"id": 22},
                  "user": {"username": "developer"},
                  "object_attributes": {
                    "action": "update",
                    "iid": 9,
                    "oldrev": "previous-sha",
                    "last_commit": {"id": "head-sha"}
                  }
                }
                """;
        assertThat(postWebhook("test-webhook-secret", "Merge Request Hook", "mr-delivery-1", payload)
                .getStatusCode().value()).isEqualTo(202);

        assertThat(postWebhook("test-webhook-secret", "Merge Request Hook", "mr-delivery-2", payload)
                .getStatusCode().value()).isEqualTo(200);

        List<String> semanticKeys = jdbcClient.sql("""
                        SELECT event_key FROM processed_events
                        WHERE event_key LIKE 'MR_REVIEW:%' OR event_key LIKE 'SECURITY_CHECK:%'
                        ORDER BY event_key
                        """)
                .query(String.class)
                .list();
        assertThat(semanticKeys)
                .containsExactly("MR_REVIEW:22:9:head-sha", "SECURITY_CHECK:22:9:head-sha");
        WebhookTask firstTask = handledTasks.poll(3, TimeUnit.SECONDS);
        WebhookTask secondTask = handledTasks.poll(3, TimeUnit.SECONDS);
        assertThat(Set.of(firstTask.useCase(), secondTask.useCase()))
                .containsExactlyInAnyOrder(UseCaseType.MR_REVIEW, UseCaseType.SECURITY_CHECK);
        assertThat(handledTasks).isEmpty();
    }

    @Test
    void routesMentionAndFailedPipelineEventsToTheirMergeRequest() throws Exception {
        String notePayload = """
                {
                  "project": {"id": 31},
                  "user": {"username": "developer"},
                  "object_attributes": {
                    "id": 501,
                    "action": "create",
                    "note": "Please @WILLOW fix this",
                    "noteable_type": "MergeRequest",
                    "noteable_iid": 12,
                    "discussion_id": "discussion-1"
                  }
                }
                """;
        String pipelinePayload = """
                {
                  "project": {"id": 31},
                  "user": {"username": "developer"},
                  "object_attributes": {"id": 700, "status": "failed"},
                  "merge_request": {"iid": 12}
                }
                """;

        assertThat(postWebhook("test-webhook-secret", "Note Hook", "note-delivery", notePayload)
                .getStatusCode().value()).isEqualTo(202);
        assertThat(postWebhook("test-webhook-secret", "Pipeline Hook", "pipeline-delivery", pipelinePayload)
                .getStatusCode().value()).isEqualTo(202);

        WebhookTask noteTask = handledTasks.poll(3, TimeUnit.SECONDS);
        WebhookTask pipelineTask = handledTasks.poll(3, TimeUnit.SECONDS);
        List<WebhookTask> tasks = List.of(noteTask, pipelineTask);
        assertThat(Set.of(noteTask.useCase(), pipelineTask.useCase()))
                .containsExactlyInAnyOrder(UseCaseType.COMMENT_FIX, UseCaseType.PIPELINE_FIX);
        noteTask = tasks.stream().filter(task -> task.useCase() == UseCaseType.COMMENT_FIX)
                .findFirst().orElseThrow();
        pipelineTask = tasks.stream().filter(task -> task.useCase() == UseCaseType.PIPELINE_FIX)
                .findFirst().orElseThrow();
        assertThat(noteTask.lockKey()).isEqualTo("gitlab:31:mr:12");
        assertThat(pipelineTask.lockKey()).isEqualTo("gitlab:31:mr:12");
        assertThat(noteTask.attributes()).containsEntry("discussionId", "discussion-1");
        assertThat(pipelineTask.targetType()).isEqualTo("PIPELINE");
        assertThat(pipelineTask.targetIid()).isEqualTo("12");
        assertThat(pipelineTask.attributes()).containsEntry("pipelineId", "700");

        assertThat(postWebhook("test-webhook-secret", "Note Hook", "note-retry", notePayload)
                .getStatusCode().value()).isEqualTo(200);
        assertThat(postWebhook("test-webhook-secret", "Note Hook", "note-edit", notePayload.replace(
                        "\"action\": \"create\"", "\"action\": \"update\""))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(postWebhook("test-webhook-secret", "Note Hook", "note-email", notePayload.replace(
                        "Please @WILLOW fix this", "Contact contact@willow.be or @willowsmith"))
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void routesBranchPipelineFailuresWithoutAnEmbeddedMergeRequest() throws Exception {
        String pipelinePayload = """
                {
                  "project": {"id": 31},
                  "user": {"username": "developer"},
                  "object_attributes": {
                    "id": 701,
                    "status": "failed",
                    "ref": "team-helper/pipeline-fix-12-700"
                  }
                }
                """;

        assertThat(postWebhook("test-webhook-secret", "Pipeline Hook",
                "branch-pipeline-delivery", pipelinePayload).getStatusCode().value()).isEqualTo(202);

        WebhookTask pipelineTask = handledTasks.poll(3, TimeUnit.SECONDS);
        assertThat(pipelineTask).isNotNull();
        assertThat(pipelineTask.useCase()).isEqualTo(UseCaseType.PIPELINE_FIX);
        assertThat(pipelineTask.targetIid()).isEqualTo("701");
        assertThat(pipelineTask.attributes())
                .containsEntry("pipelineId", "701")
                .containsEntry("pipelineRef", "team-helper/pipeline-fix-12-700")
                .doesNotContainKey("mergeRequestIid");
        assertThat(handledTasks).isEmpty();
    }

    @Test
    void onlyStartsIssueFixWhenReadyLabelIsNewlyAdded() throws Exception {
        String unchangedReadyLabel = """
                {
                  "project": {"id": 44},
                  "user": {"username": "developer"},
                  "object_attributes": {"action": "update", "iid": 71},
                  "labels": [{"title": "willow::ready"}],
                  "changes": {
                    "labels": {
                      "previous": [{"title": "willow::ready"}],
                      "current": [{"title": "willow::ready"}]
                    }
                  }
                }
                """;
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", "issue-update-existing-ready",
                unchangedReadyLabel).getStatusCode().value()).isEqualTo(200);
        assertThat(handledTasks).isEmpty();

        String newlyReady = """
                {
                  "project": {"id": 44},
                  "user": {"username": "developer"},
                  "object_attributes": {"action": "update", "iid": 72},
                  "labels": [{"title": "willow::ready"}],
                  "changes": {
                    "labels": {
                      "previous": [{"title": "team::payments"}],
                      "current": [{"title": "team::payments"}, {"title": "willow::ready"}]
                    }
                  }
                }
                """;
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", "issue-add-ready",
                newlyReady).getStatusCode().value()).isEqualTo(202);
        assertThat(handledTasks.poll(3, TimeUnit.SECONDS).useCase()).isEqualTo(UseCaseType.ISSUE_FIX);
        assertThat(handledTasks).isEmpty();
        assertThat(jdbcClient.sql("""
                        SELECT COUNT(*) FROM processed_events
                        WHERE event_key = 'ISSUE_FIX:44:72'
                        """)
                .query(Integer.class)
                .single()).isEqualTo(1);

        assertThat(postWebhook("test-webhook-secret", "Issue Hook", "issue-add-ready-retry",
                newlyReady).getStatusCode().value()).isEqualTo(200);
        assertThat(handledTasks).isEmpty();
    }

    @Test
    void ignoresWillowLabelOnlyIssueUpdatesButStillTriagesContentChanges() throws Exception {
        String labelOnlyUpdate = """
                {
                  "project": {"id": 45},
                  "user": {"username": "project-token-bot"},
                  "object_attributes": {"action": "update", "iid": 81},
                  "labels": [{"title": "team::platform"}],
                  "changes": {
                    "labels": {
                      "previous": [],
                      "current": [{"title": "team::platform"}]
                    }
                  }
                }
                """;
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", "triage-label-update",
                labelOnlyUpdate).getStatusCode().value()).isEqualTo(200);
        assertThat(handledTasks).isEmpty();

        String contentAndLabelUpdate = labelOnlyUpdate.replace(
                "\"labels\": {",
                "\"description\": {\"previous\": \"Old\", \"current\": \"New\"},\n"
                        + "    \"labels\": {");
        assertThat(postWebhook("test-webhook-secret", "Issue Hook", "triage-content-update",
                contentAndLabelUpdate).getStatusCode().value()).isEqualTo(202);
        assertThat(handledTasks.poll(3, TimeUnit.SECONDS).useCase()).isEqualTo(UseCaseType.TRIAGE);
        assertThat(handledTasks).isEmpty();
    }

    @Test
    void serializesTasksWithTheSameLockKey() throws Exception {
        WebhookTask first = testTask(UseCaseType.TRIAGE, "shared-mr-lock");
        WebhookTask second = testTask(UseCaseType.COMMENT_FIX, "shared-mr-lock");
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondFinished = new CountDownLatch(1);
        AtomicBoolean firstFinished = new AtomicBoolean();
        AtomicBoolean overlapped = new AtomicBoolean();

        dispatcher.dispatch(first, () -> {
            firstStarted.countDown();
            await(releaseFirst);
            firstFinished.set(true);
            return RunStatus.COMPLETED;
        });
        assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();
        dispatcher.dispatch(second, () -> {
            if (!firstFinished.get()) {
                overlapped.set(true);
            }
            secondFinished.countDown();
            return RunStatus.COMPLETED;
        });

        releaseFirst.countDown();
        assertThat(secondFinished.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(overlapped).isFalse();
    }

    @Test
    void marksRunsThatExceedTheEurBudget() throws Exception {
        CountDownLatch actionCalled = new CountDownLatch(1);
        dispatcher.dispatch(testTask(UseCaseType.MR_REVIEW, "budget-lock"), () -> {
            actionCalled.countDown();
            RunBudgetContext.CURRENT.get().assertWithinBudget();
            throw new AssertionError("A zero EUR budget must fail before model work");
        });

        assertThat(actionCalled.await(3, TimeUnit.SECONDS)).isTrue();
        awaitKpi("BUDGET_EXCEEDED");
    }

    @Test
    void issueFixRunsGetTheirOwnLargerBudgetWhileOtherUseCasesKeepTheDefault() throws Exception {
        java.util.concurrent.atomic.AtomicReference<RunBudgetContext> issueFixBudget =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<RunBudgetContext> reviewBudget =
                new java.util.concurrent.atomic.AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(2);

        dispatcher.dispatch(testTask(UseCaseType.ISSUE_FIX, "issue-fix-budget-lock"), () -> {
            issueFixBudget.set(RunBudgetContext.CURRENT.get());
            finished.countDown();
            return RunStatus.COMPLETED;
        });
        dispatcher.dispatch(testTask(UseCaseType.MR_REVIEW, "review-budget-lock"), () -> {
            reviewBudget.set(RunBudgetContext.CURRENT.get());
            finished.countDown();
            return RunStatus.COMPLETED;
        });

        assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(issueFixBudget.get().maxTokensPerJob()).isEqualTo(90_000);
        assertThat(issueFixBudget.get().maxCostEurPerJob()).isEqualTo(1.5);
        assertThat(issueFixBudget.get().maxDurationMillis()).isEqualTo(600_000);
        assertThat(reviewBudget.get().maxTokensPerJob()).isEqualTo(32_000);
        assertThat(reviewBudget.get().maxCostEurPerJob()).isZero();
        assertThat(reviewBudget.get().maxDurationMillis()).isEqualTo(2_000);
    }

    @Test
    void rejectedModelOutputIsRecordedAsAFailedRunWithItsReason() throws Exception {
        WebhookTask task = new WebhookTask(
                UseCaseType.ISSUE_FIX, "rejected-output-test", "ISSUE", "9", "rejected-output-lock", Map.of());

        dispatcher.dispatch(task, () -> {
            throw new com.willow.domain.model.ModelOutputRejectedException("The plan changes src/A.java but "
                    + "that file does not exist");
        });

        awaitKpi("FAILED", "rejected-output-test", "9");
        String summary = jdbcClient.sql("SELECT decision_summary FROM kpi_logs WHERE project_id = :projectId")
                .param("projectId", "rejected-output-test").query(String.class).single();
        assertThat(summary).isEqualTo("Model output rejected: The plan changes src/A.java but that file "
                + "does not exist");
    }

    @Test
    void interruptsRunsThatExceedTheTimeBudgetAndPersistsTheBudgetStatus() throws Exception {
        CountDownLatch actionCalled = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        WebhookTask task = new WebhookTask(
                UseCaseType.MR_REVIEW, "dispatcher-time-test", "MERGE_REQUEST", "time-budget",
                "time-budget-lock", Map.of());

        dispatcher.dispatch(task, () -> {
            actionCalled.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException exception) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Task interrupted at its time budget", exception);
            }
            return RunStatus.COMPLETED;
        });

        assertThat(actionCalled.await(3, TimeUnit.SECONDS)).isTrue();
        awaitKpi("BUDGET_EXCEEDED", "dispatcher-time-test", "time-budget");
        assertThat(interrupted).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (spanExporter.getFinishedSpanItems().stream()
                .noneMatch(span -> span.getName().equals("willow.task")
                        && span.getAttributes().get(AttributeKey.booleanKey("willow.budget.exceeded")))) {
            if (System.nanoTime() >= deadline) {
                break;
            }
            Thread.sleep(10);
        }
        assertThat(spanExporter.getFinishedSpanItems()).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("willow.task");
            assertThat(span.getAttributes().get(AttributeKey.stringKey("willow.budget.reason")))
                    .contains("Time budget exceeded");
        });
    }

    private void awaitKpi(String expectedStatus) throws InterruptedException {
        awaitKpi(expectedStatus, "dispatcher-test", null);
    }

    private void awaitKpi(String expectedStatus, String projectId, String targetIid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            String sql = """
                    SELECT COUNT(*) FROM kpi_logs
                    WHERE project_id = :projectId AND status = :status
                    """ + (targetIid == null ? "" : " AND target_iid = :targetIid");
            var query = jdbcClient.sql(sql)
                    .param("projectId", projectId)
                    .param("status", expectedStatus);
            if (targetIid != null) {
                query = query.param("targetIid", targetIid);
            }
            Integer count = query
                    .query(Integer.class)
                    .single();
            if (count > 0) {
                return;
            }
            Thread.sleep(10);
        }
        String latestSql = "SELECT status FROM kpi_logs WHERE project_id = :projectId"
                + (targetIid == null ? "" : " AND target_iid = :targetIid")
                + " ORDER BY created_at DESC LIMIT 1";
        var query = jdbcClient.sql(latestSql).param("projectId", projectId);
        if (targetIid != null) {
            query = query.param("targetIid", targetIid);
        }
        assertThat(query
                .query(String.class)
                .optional())
                .contains(expectedStatus);
    }

    private static WebhookTask testTask(UseCaseType useCase, String lockKey) {
        return new WebhookTask(useCase, "dispatcher-test", "MERGE_REQUEST", "1", lockKey, Map.of());
    }

    private org.springframework.http.ResponseEntity<Void> postWebhook(
            String token, String event, String eventUuid, String body) {
        return webhookController.receiveGitLabWebhook(
                token, event, eventUuid, null, null, null, body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the first task to finish");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the first task", exception);
        }
    }

    private static String issuePayload() {
        return """
                {
                  "project": {"id": 11},
                  "user": {"username": "developer"},
                  "object_attributes": {"action": "open", "iid": "7"},
                  "labels": []
                }
                """;
    }

    @Configuration
    static class HandlerConfiguration {

        @Bean
        BlockingQueue<WebhookTask> handledTasks() {
            return new LinkedBlockingQueue<>();
        }

        @Bean
        WebhookTaskHandler triageHandler(BlockingQueue<WebhookTask> handledTasks) {
            return handler(UseCaseType.TRIAGE, handledTasks);
        }

        @Bean
        WebhookTaskHandler issueFixHandler(BlockingQueue<WebhookTask> handledTasks) {
            return handler(UseCaseType.ISSUE_FIX, handledTasks);
        }

        @Bean
        WebhookTaskHandler reviewHandler(BlockingQueue<WebhookTask> handledTasks) {
            return handler(UseCaseType.MR_REVIEW, handledTasks);
        }

        @Bean
        WebhookTaskHandler securityHandler(BlockingQueue<WebhookTask> handledTasks) {
            return handler(UseCaseType.SECURITY_CHECK, handledTasks);
        }

        @Bean
        WebhookTaskHandler commentFixHandler(BlockingQueue<WebhookTask> handledTasks) {
            return handler(UseCaseType.COMMENT_FIX, handledTasks);
        }

        @Bean
        WebhookTaskHandler pipelineFixHandler(BlockingQueue<WebhookTask> handledTasks) {
            return handler(UseCaseType.PIPELINE_FIX, handledTasks);
        }

        private static WebhookTaskHandler handler(UseCaseType useCase, BlockingQueue<WebhookTask> handledTasks) {
            return new WebhookTaskHandler() {
                @Override
                public UseCaseType useCase() {
                    return useCase;
                }

                @Override
                public RunStatus handle(WebhookTask task) {
                    handledTasks.add(task);
                    return RunStatus.COMPLETED;
                }
            };
        }

        @TestConfiguration
        static class TraceConfiguration {

            @Bean
            InMemorySpanExporter testSpanExporter() {
                return InMemorySpanExporter.create();
            }

            @Bean(destroyMethod = "close")
            SdkTracerProvider testTracerProvider(InMemorySpanExporter exporter) {
                return SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                        .build();
            }

            @Bean
            @Primary
            Tracer testTracer(SdkTracerProvider provider) {
                return OpenTelemetrySdk.builder()
                        .setTracerProvider(provider)
                        .build()
                        .getTracer("com.willow.test");
            }
        }
    }
}
