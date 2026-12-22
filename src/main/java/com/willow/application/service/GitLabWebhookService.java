package com.willow.application.service;

import com.willow.application.port.in.WebhookIngestionUseCase;
import com.willow.application.port.out.KpiFeedbackPort;
import com.willow.application.port.out.WebhookTaskDispatchPort;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.model.WebhookDeduplicationResult;
import com.willow.domain.port.out.ScmPort;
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

    private final WebhookDeduplicationPort deduplicationPort;
    private final WebhookTaskDispatchPort dispatchPort;
    private final Map<UseCaseType, WebhookTaskHandler> handlers;
    private final String botUsername;
    private final BotIdentity botIdentity;
    private final Pattern botMention;
    private final KpiFeedbackPort kpiFeedbackPort;
    private ScmPort scmPort;

    public GitLabWebhookService(
            WebhookDeduplicationPort deduplicationPort,
            WebhookTaskDispatchPort dispatchPort,
            List<WebhookTaskHandler> handlers,
            BotIdentity botIdentity,
            @Value("${willow.security.bot-username:}") String botUsername) {
        this(deduplicationPort, dispatchPort, handlers, botIdentity, botUsername, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitLabWebhookService(
            WebhookDeduplicationPort deduplicationPort,
            WebhookTaskDispatchPort dispatchPort,
            List<WebhookTaskHandler> handlers,
            BotIdentity botIdentity,
            @Value("${willow.security.bot-username:}") String botUsername,
            KpiFeedbackPort kpiFeedbackPort) {
        this.deduplicationPort = deduplicationPort;
        this.dispatchPort = dispatchPort;
        this.kpiFeedbackPort = kpiFeedbackPort;
        this.handlers = handlers.stream().collect(Collectors.toUnmodifiableMap(
                handler -> handler.useCase(),
                handler -> handler));
        this.botIdentity = botIdentity;
        this.botUsername = botUsername == null ? "" : botUsername.trim().replaceFirst("^@", "");
        List<String> mentionNames = new ArrayList<>(List.of(botIdentity.slug()));
        if (!this.botUsername.isBlank()) {
            mentionNames.add(this.botUsername);
        }
        String alternatives = mentionNames.stream().distinct()
                .map(Pattern::quote)
                .collect(Collectors.joining("|"));
        this.botMention = Pattern.compile("(?<![\\w.-])@(?:" + alternatives + ")(?![\\w-]|\\.\\w)",
                Pattern.CASE_INSENSITIVE);
    }

    /** Used to judge Willow's inline review comments when a merge request is merged or closed. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setScmPort(ScmPort scmPort) {
        this.scmPort = scmPort;
    }

    @Override
    public WebhookIngestionResult ingest(GitLabWebhookEvent event) {
        // A pipeline's user is whoever triggered it, and that is Willow itself for pipelines on its own branches;
        // those results (evidence, auto-fix) must still be processed. Pipeline handling is bounded by the attempt limit.
        boolean pipelineEvent = "Pipeline Hook".equalsIgnoreCase(event.eventType());
        if (!pipelineEvent && !botUsername.isBlank() && botUsername.equals(event.username())) {
            LOGGER.info("Ignored GitLab webhook from bot user: event={}, projectId={}, user={}",
                    event.eventType(), event.projectId(), event.username());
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
        boolean feedbackRelevant = feedbackRelevant(event);
        if (routedTasks.isEmpty() && !feedbackRelevant) {
            LOGGER.info("Ignored GitLab webhook (no matching route): event={}, action={}, projectId={}",
                    event.eventType(), event.action(), event.projectId());
            return WebhookIngestionResult.IGNORED;
        }
        if (event.projectId() == null) {
            if (routedTasks.isEmpty()) {
                return WebhookIngestionResult.IGNORED;
            }
            LOGGER.warn("Rejected GitLab webhook: missing projectId (event={})", event.eventType());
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
                routedTasks.isEmpty()
                        ? ("Issue Hook".equalsIgnoreCase(event.eventType())
                        ? UseCaseType.TRIAGE : UseCaseType.MR_REVIEW)
                        : routedTasks.getFirst().task().useCase(),
                semanticKeys);
        if (!result.deliveryClaimed()) {
            LOGGER.info("Ignored duplicate GitLab webhook delivery: event={}, projectId={}, deliveryKey={}",
                    event.eventType(), event.projectId(), deliveryKey);
            return WebhookIngestionResult.IGNORED;
        }
        // Only a delivery that was not seen before counts towards the KPIs, so redeliveries are not counted twice.
        recordKpiFeedback(event);
        if (routedTasks.isEmpty()) {
            return WebhookIngestionResult.IGNORED;
        }

        boolean dispatched = false;
        for (RoutedTask routedTask : routedTasks) {
            WebhookTask task = withProjectLocation(routedTask.task(), event);
            if (routedTask.semanticKey() != null
                    && !result.claimedSemanticKeys().contains(routedTask.semanticKey())) {
                LOGGER.info("Skipped duplicate semantic task: useCase={}, projectId={}, target={}:{}, semanticKey={}",
                        task.useCase(), task.projectId(), task.targetType(), task.targetIid(),
                        routedTask.semanticKey());
                continue;
            }
            String semanticKey = routedTask.semanticKey();
            dispatchPort.dispatch(task, () -> handleAndReleaseOnFailure(task, semanticKey));
            LOGGER.info("Received GitLab webhook -> dispatched: event={}, useCase={}, projectId={}, target={}:{}",
                    event.eventType(), task.useCase(), task.projectId(), task.targetType(), task.targetIid());
            dispatched = true;
        }
        return dispatched ? WebhookIngestionResult.ACCEPTED : WebhookIngestionResult.IGNORED;
    }

    private static WebhookTask withProjectLocation(WebhookTask task, GitLabWebhookEvent event) {
        Map<String, String> attributes = new LinkedHashMap<>(task.attributes());
        if (event.projectPath() != null) {
            attributes.put("projectPath", event.projectPath());
        }
        if (event.projectWebUrl() != null) {
            attributes.put("projectWebUrl", event.projectWebUrl());
        }
        return task(task.useCase(), task.projectId(), task.targetType(), task.targetIid(), task.lockKey(),
                attributes);
    }

    /** A run that failed must not block the same trigger for days: its semantic key is released. */
    private RunStatus handleAndReleaseOnFailure(WebhookTask task, String semanticKey) {
        RunStatus status;
        try {
            status = handle(task);
        } catch (RuntimeException | Error exception) {
            release(semanticKey);
            throw exception;
        }
        if (status == RunStatus.FAILED || status == RunStatus.BUDGET_EXCEEDED) {
            release(semanticKey);
        }
        return status;
    }

    private void release(String semanticKey) {
        if (semanticKey == null) {
            return;
        }
        try {
            deduplicationPort.release(semanticKey);
        } catch (RuntimeException exception) {
            LOGGER.warn("Could not release semantic key {}", semanticKey, exception);
        }
    }

    private static boolean feedbackRelevant(GitLabWebhookEvent event) {
        if ("Issue Hook".equalsIgnoreCase(event.eventType())) {
            return "update".equalsIgnoreCase(event.action()) && event.labelsChangePresent();
        }
        if ("Merge Request Hook".equalsIgnoreCase(event.eventType())) {
            return "merge".equalsIgnoreCase(event.action()) || "close".equalsIgnoreCase(event.action())
                    || ("update".equalsIgnoreCase(event.action()) && event.oldRevision() != null);
        }
        return false;
    }

    private RunStatus handle(WebhookTask task) {
        WebhookTaskHandler handler = handlers.get(task.useCase());
        if (handler == null) {
            throw new IllegalStateException("No webhook handler registered for " + task.useCase());
        }
        return handler.handle(task);
    }

    private void recordKpiFeedback(GitLabWebhookEvent event) {
        if (kpiFeedbackPort == null || event.projectId() == null) {
            return;
        }
        if ("Issue Hook".equalsIgnoreCase(event.eventType())
                && "update".equalsIgnoreCase(event.action())
                && event.labelsChangePresent()) {
            for (String removedLabel : event.previousLabels()) {
                if (!containsLabel(event.labels(), removedLabel)
                        && (removedLabel.toLowerCase(Locale.ROOT).startsWith("team::")
                        || removedLabel.toLowerCase(Locale.ROOT).startsWith("priority::"))) {
                    kpiFeedbackPort.record(event.projectId(), event.issueIid(),
                            "TRIAGE_OVERRIDDEN", 1.0, removedLabel);
                }
            }
        }
        if ("Merge Request Hook".equalsIgnoreCase(event.eventType())
                && "merge".equalsIgnoreCase(event.action())
                && event.mergeRequestIid() != null) {
            kpiFeedbackPort.record(event.projectId(), event.mergeRequestIid(),
                    "MR_MERGED", 1.0, null);
        }
        if ("Merge Request Hook".equalsIgnoreCase(event.eventType())
                && ("merge".equalsIgnoreCase(event.action()) || "close".equalsIgnoreCase(event.action()))
                && event.mergeRequestIid() != null) {
            recordCommentOutcomes(event);
        }
        if ("Merge Request Hook".equalsIgnoreCase(event.eventType())
                && event.mergeRequestIid() != null
                && isHumanPushToBotBranch(event)) {
            kpiFeedbackPort.record(event.projectId(), event.mergeRequestIid(),
                    "MR_HUMAN_EDITED", 1.0, null);
        }
    }

    /**
     * When a merge request ends, each of Willow's inline review comments counts as resolved (the thread was
     * resolved) or dismissed (it was left open).
     */
    private void recordCommentOutcomes(GitLabWebhookEvent event) {
        if (scmPort == null || botUsername.isBlank()) {
            return;
        }
        try {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (var thread : scmPort.getMergeRequestDiscussions(event.projectId(), event.mergeRequestIid())) {
                if (thread.filePath() == null || thread.filePath().isBlank()
                        || !botUsername.equals(thread.authorUsername())
                        || !seen.add(thread.discussionId())) {
                    continue;
                }
                kpiFeedbackPort.record(event.projectId(), event.mergeRequestIid(),
                        thread.resolved() ? "COMMENT_RESOLVED" : "COMMENT_DISMISSED", 1.0, null);
            }
        } catch (RuntimeException exception) {
            LOGGER.warn("Could not evaluate review comments of closed merge request: projectId={}, mr=!{}",
                    event.projectId(), event.mergeRequestIid(), exception);
        }
    }

    /**
     * A push by someone else to one of Willow's branches. Without a configured bot username Willow's
     * own pushes cannot be told apart, so nothing is counted. Merging another Willow branch in is not
     * a rewrite.
     */
    private boolean isHumanPushToBotBranch(GitLabWebhookEvent event) {
        String prefix = botIdentity.slug() + "/";
        return !botUsername.isBlank()
                && "update".equalsIgnoreCase(event.action())
                && event.oldRevision() != null
                && event.sourceBranch() != null
                && event.sourceBranch().startsWith(prefix)
                && (event.lastCommitMessage() == null
                || !event.lastCommitMessage().startsWith("Merge branch '" + prefix));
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

        String readyLabel = botIdentity.label("ready");
        boolean readyLabelAdded = containsLabel(event.labels(), readyLabel)
                && ("open".equals(action)
                || (event.labelsChangePresent() && !containsLabel(event.previousLabels(), readyLabel)));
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
                || !botMention.matcher(note).find()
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
        String pipelineRef = event.pipelineRef();
        // A finished pipeline, passed or failed, updates the evidence block; only a failed one is analysed.
        if (!("failed".equals(event.pipelineStatus()) || "success".equals(event.pipelineStatus()))
                || pipelineId == null
                || (mrIid == null && (pipelineRef == null || pipelineRef.isBlank()))) {
            return List.of();
        }
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("pipelineId", pipelineId);
        attributes.put("pipelineStatus", event.pipelineStatus());
        if (mrIid != null) {
            attributes.put("mergeRequestIid", mrIid);
        }
        if (pipelineRef != null && !pipelineRef.isBlank()) {
            attributes.put("pipelineRef", pipelineRef);
        }
        String targetIid = mrIid == null ? pipelineId : mrIid;
        String lockKey = mrIid == null
                ? "gitlab:" + event.projectId() + ":pipeline:" + pipelineId
                : "gitlab:" + event.projectId() + ":mr:" + mrIid;
        return List.of(new RoutedTask(task(UseCaseType.PIPELINE_FIX, event.projectId(), "PIPELINE", targetIid,
                lockKey, attributes),
                "PIPELINE_FIX:" + event.projectId() + ":" + pipelineId));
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

    private static boolean containsLabel(List<String> labels, String candidate) {
        return labels.stream().anyMatch(label -> candidate.equalsIgnoreCase(label));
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
