package com.willow.application.service;

import com.willow.application.port.in.WebhookIngestionUseCase;
import com.willow.application.port.out.WebhookTaskDispatchPort;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.model.WebhookDeduplicationResult;
import com.willow.domain.port.out.WebhookDeduplicationPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class GitLabWebhookService implements WebhookIngestionUseCase {

    private static final Logger LOGGER = LoggerFactory.getLogger(GitLabWebhookService.class);
    private static final Pattern WILLOW_MENTION =
            Pattern.compile("(?<![\\w.-])@willow\\b", Pattern.CASE_INSENSITIVE);

    private final WebhookDeduplicationPort deduplicationPort;
    private final WebhookTaskDispatchPort dispatchPort;
    private final Map<UseCaseType, WebhookTaskHandler> handlers;
    private final String botUsername;

    public GitLabWebhookService(
            WebhookDeduplicationPort deduplicationPort,
            WebhookTaskDispatchPort dispatchPort,
            List<WebhookTaskHandler> handlers,
            @Value("${willow.security.bot-username:willow-bot}") String botUsername) {
        this.deduplicationPort = deduplicationPort;
        this.dispatchPort = dispatchPort;
        this.handlers = handlers.stream().collect(Collectors.toUnmodifiableMap(
                handler -> handler.useCase(),
                handler -> handler));
        this.botUsername = botUsername;
    }

    @Override
    public WebhookIngestionResult ingest(GitLabWebhookEvent event) {
        if (event.username() != null && botUsername.equals(event.username())) {
            return WebhookIngestionResult.IGNORED;
        }

        List<RoutedTask> routedTasks = route(event).stream()
                .filter(routedTask -> {
                    if (handlers.containsKey(routedTask.task().useCase())) {
                        return true;
                    }
                    LOGGER.warn("Skipping webhook task for unimplemented use case: useCase={}, projectId={}, target={}",
                            routedTask.task().useCase(), routedTask.task().projectId(),
                            routedTask.task().targetIid());
                    return false;
                })
                .toList();
        if (routedTasks.isEmpty()) {
            return WebhookIngestionResult.IGNORED;
        }
        if (event.projectId() == null) {
            return WebhookIngestionResult.INVALID_REQUEST;
        }

        String deliveryKey = "GITLAB:" + (event.eventUuid() == null || event.eventUuid().isBlank()
                ? sha256(event.rawBody())
                : event.eventUuid());
        Map<String, UseCaseType> semanticKeys = new LinkedHashMap<>();
        for (RoutedTask routedTask : routedTasks) {
            if (routedTask.semanticKey() != null) {
                semanticKeys.put(routedTask.semanticKey(), routedTask.task().useCase());
            }
        }
        WebhookDeduplicationResult result = deduplicationPort.claim(
                deliveryKey,
                event.projectId(),
                routedTasks.getFirst().task().useCase(),
                semanticKeys);
        if (!result.deliveryClaimed()) {
            return WebhookIngestionResult.IGNORED;
        }

        boolean dispatched = false;
        for (RoutedTask routedTask : routedTasks) {
            if (routedTask.semanticKey() != null
                    && !result.claimedSemanticKeys().contains(routedTask.semanticKey())) {
                continue;
            }
            dispatchPort.dispatch(routedTask.task(), () -> handle(routedTask.task()));
            dispatched = true;
        }
        return dispatched ? WebhookIngestionResult.ACCEPTED : WebhookIngestionResult.IGNORED;
    }

    private RunStatus handle(WebhookTask task) {
        WebhookTaskHandler handler = handlers.get(task.useCase());
        if (handler == null) {
            throw new IllegalStateException("No webhook handler registered for " + task.useCase());
        }
        return handler.handle(task);
    }

    private List<RoutedTask> route(GitLabWebhookEvent event) {
        if (event.eventType() == null) {
            return List.of();
        }
        return switch (event.eventType().toLowerCase(Locale.ROOT)) {
            case "issue hook" -> routeIssue(event);
            case "merge request hook" -> routeMergeRequest(event);
            case "note hook" -> routeNote(event);
            case "pipeline hook" -> routePipeline(event);
            default -> List.of();
        };
    }

    private List<RoutedTask> routeIssue(GitLabWebhookEvent event) {
        String action = event.action();
        String issueIid = event.issueIid();
        if (!("open".equals(action) || "update".equals(action)) || issueIid == null) {
            return List.of();
        }
        String lockKey = "gitlab:" + event.projectId() + ":issue:" + issueIid;
        List<RoutedTask> tasks = new ArrayList<>();
        boolean triageRelevant = "open".equals(action)
                || ("update".equals(action)
                && (!event.labelsChangePresent() || event.issueContentChanged()));
        if (triageRelevant) {
            tasks.add(new RoutedTask(task(UseCaseType.TRIAGE, event.projectId(), "ISSUE", issueIid, lockKey,
                    Map.of("action", action)), null));
        }

        boolean readyLabelAdded = event.labels().contains("willow::ready")
                && ("open".equals(action)
                || (event.labelsChangePresent() && !event.previousLabels().contains("willow::ready")));
        if (readyLabelAdded) {
            tasks.add(new RoutedTask(task(UseCaseType.ISSUE_FIX, event.projectId(), "ISSUE", issueIid, lockKey,
                    Map.of("action", action)),
                    "ISSUE_FIX:" + event.projectId() + ":" + issueIid));
        }
        return tasks;
    }

    private List<RoutedTask> routeMergeRequest(GitLabWebhookEvent event) {
        String action = event.action();
        String mrIid = event.mergeRequestIid();
        String headSha = event.headSha();
        boolean actionable = "open".equals(action) || "reopen".equals(action)
                || ("update".equals(action) && event.oldRevision() != null);
        if (!actionable || mrIid == null || headSha == null) {
            return List.of();
        }
        String lockKey = "gitlab:" + event.projectId() + ":mr:" + mrIid;
        String semanticPrefix = event.projectId() + ":" + mrIid + ":" + headSha;
        return List.of(
                new RoutedTask(task(UseCaseType.MR_REVIEW, event.projectId(), "MERGE_REQUEST", mrIid, lockKey,
                        Map.of("headSha", headSha, "action", action)),
                        "MR_REVIEW:" + semanticPrefix),
                new RoutedTask(task(UseCaseType.SECURITY_CHECK, event.projectId(), "MERGE_REQUEST", mrIid,
                        "gitlab:" + event.projectId() + ":sec:" + mrIid,
                        Map.of("headSha", headSha, "action", action)),
                        "SECURITY_CHECK:" + semanticPrefix));
    }

    private List<RoutedTask> routeNote(GitLabWebhookEvent event) {
        String action = event.action();
        String note = event.note();
        String mrIid = event.mergeRequestIid();
        if (!"MergeRequest".equals(event.noteableType())
                || (action != null && !"create".equals(action))
                || note == null
                || !WILLOW_MENTION.matcher(note).find()
                || mrIid == null) {
            return List.of();
        }
        String semanticKey = event.noteId() == null || event.noteId().isBlank()
                ? null
                : "COMMENT_FIX:" + event.projectId() + ":" + mrIid + ":" + event.noteId();
        return List.of(new RoutedTask(task(UseCaseType.COMMENT_FIX, event.projectId(), "MERGE_REQUEST", mrIid,
                "gitlab:" + event.projectId() + ":mr:" + mrIid, Map.of(
                        "note", note,
                        "noteId", valueOrEmpty(event.noteId()),
                        "discussionId", valueOrEmpty(event.discussionId()))), semanticKey));
    }

    private List<RoutedTask> routePipeline(GitLabWebhookEvent event) {
        String mrIid = event.pipelineMergeRequestIid();
        String pipelineId = event.pipelineId();
        if (!"failed".equals(event.pipelineStatus()) || mrIid == null || pipelineId == null) {
            return List.of();
        }
        return List.of(new RoutedTask(task(UseCaseType.PIPELINE_FIX, event.projectId(), "PIPELINE", pipelineId,
                "gitlab:" + event.projectId() + ":mr:" + mrIid,
                Map.of("mergeRequestIid", mrIid, "pipelineId", pipelineId)), null));
    }

    private static WebhookTask task(
            UseCaseType useCase,
            String projectId,
            String targetType,
            String targetIid,
            String lockKey,
            Map<String, String> attributes) {
        return new WebhookTask(useCase, projectId, targetType, targetIid, lockKey, attributes);
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String sha256(String body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private record RoutedTask(WebhookTask task, String semanticKey) {
    }
}
