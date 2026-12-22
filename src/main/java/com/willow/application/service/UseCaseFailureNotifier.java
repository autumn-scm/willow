package com.willow.application.service;

import com.willow.domain.port.out.ScmPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * Posts sanitized, human-readable failure feedback back to GitLab when a use-case run
 * cannot complete or rejects model output, without masking the underlying failure status.
 */
@Service
public class UseCaseFailureNotifier {

    private static final Logger LOGGER = LoggerFactory.getLogger(UseCaseFailureNotifier.class);
    private static final int MAX_REASON_LENGTH = 400;

    private final ScmPort scmPort;
    private final GuardrailsService guardrails;
    private final BotIdentity botIdentity;

    @Autowired
    public UseCaseFailureNotifier(ScmPort scmPort, GuardrailsService guardrails, BotIdentity botIdentity) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.guardrails = Objects.requireNonNull(guardrails, "guardrails must not be null");
        this.botIdentity = Objects.requireNonNull(botIdentity, "botIdentity must not be null");
    }

    public void notifyIssueFailure(String projectId, String issueIid, String action, Throwable cause) {
        notifyIssueFailure(projectId, issueIid, action, formatReason(projectId, cause));
    }

    public void notifyIssueFailure(String projectId, String issueIid, String action, String rawReason) {
        if (isBlank(projectId) || isBlank(issueIid)) {
            return;
        }
        String message = buildMessage(action, sanitizeReason(projectId, rawReason));
        try {
            scmPort.postIssueComment(projectId, issueIid, message);
        } catch (RuntimeException exception) {
            LOGGER.warn("Failed to post issue failure feedback: projectId={}, issue=#{}, error={}",
                    projectId, issueIid, exception.getMessage());
        }
    }

    public void notifyMergeRequestFailure(String projectId, String mrIid, String action, Throwable cause) {
        notifyMergeRequestFailure(projectId, mrIid, action, formatReason(projectId, cause));
    }

    public void notifyMergeRequestFailure(String projectId, String mrIid, String action, String rawReason) {
        if (isBlank(projectId) || isBlank(mrIid)) {
            return;
        }
        String message = buildMessage(action, sanitizeReason(projectId, rawReason));
        try {
            scmPort.postMergeRequestComment(projectId, mrIid, message);
        } catch (RuntimeException exception) {
            LOGGER.warn("Failed to post merge request failure feedback: projectId={}, mr=!{}, error={}",
                    projectId, mrIid, exception.getMessage());
        }
    }

    public void notifyCommentFixFailure(String projectId, String mrIid, String discussionId, Throwable cause) {
        notifyCommentFixFailure(projectId, mrIid, discussionId, formatReason(projectId, cause));
    }

    public void notifyCommentFixFailure(String projectId, String mrIid, String discussionId, String rawReason) {
        if (isBlank(projectId) || isBlank(mrIid)) {
            return;
        }
        String message = buildMessage("answer", sanitizeReason(projectId, rawReason));
        if (!isBlank(discussionId)) {
            try {
                scmPort.replyToDiscussion(projectId, mrIid, discussionId, message);
                return;
            } catch (RuntimeException exception) {
                LOGGER.warn("Failed to reply in discussion with failure feedback; falling back to MR comment: "
                                + "projectId={}, mr=!{}, discussionId={}, error={}",
                        projectId, mrIid, discussionId, exception.getMessage());
            }
        }
        try {
            scmPort.postMergeRequestComment(projectId, mrIid, message);
        } catch (RuntimeException exception) {
            LOGGER.warn("Failed to post comment-fix failure feedback on MR: projectId={}, mr=!{}, error={}",
                    projectId, mrIid, exception.getMessage());
        }
    }

    public String formatReason(String projectId, Throwable cause) {
        if (cause == null) {
            return "an unexpected error occurred.";
        }
        String friendly = friendlyEditFailure(cause);
        if (friendly != null) {
            LOGGER.warn("Reason shown to the user was shortened; full reason: {}", cause.getMessage());
            return sanitizeReason(projectId, friendly);
        }
        String primary = normalizeWhitespace(cause.getMessage());
        if (!primary.isBlank()) {
            return sanitizeReason(projectId, primary);
        }
        Throwable nested = cause.getCause();
        String nestedMessage = nested == null ? "" : normalizeWhitespace(nested.getMessage());
        String fallback = nestedMessage.isBlank() ? cause.getClass().getSimpleName() : nestedMessage;
        return sanitizeReason(projectId, fallback);
    }

    private static final java.util.regex.Pattern EDIT_FAILURE = java.util.regex.Pattern.compile(
            "^\\s*(?:([^\\s:]+):\\s*)?Edit \\d+: the (?:search text|anchor) (?:was not found|matches \\d+ places).*",
            java.util.regex.Pattern.DOTALL);

    /** The edit mechanics ("Edit 1", search lines, file excerpts) mean nothing to a reviewer; they stay in the log. */
    private static String friendlyEditFailure(Throwable cause) {
        if (cause == null || cause.getMessage() == null) {
            return null;
        }
        java.util.regex.Matcher matcher = EDIT_FAILURE.matcher(cause.getMessage());
        if (!matcher.matches()) {
            return null;
        }
        String file = matcher.group(1);
        return "the generated change did not fit the current code" + (file == null ? "" : " of `" + file + "`")
                + ", so nothing was committed. Please fix this manually or ask again after the code settles.";
    }

    public String sanitizeReason(String projectId, String rawReason) {
        if (isBlank(rawReason)) {
            return "an unexpected error occurred.";
        }
        String safeProjectId = isBlank(projectId) ? "unknown" : projectId;
        String redacted = guardrails.redact(rawReason, safeProjectId);
        String collapsed = normalizeWhitespace(redacted);
        if (collapsed.isEmpty()) {
            return "an unexpected error occurred.";
        }
        if (collapsed.length() > MAX_REASON_LENGTH) {
            return collapsed.substring(0, MAX_REASON_LENGTH - 3) + "...";
        }
        return collapsed;
    }

    private String buildMessage(String action, String reason) {
        String safeAction = isBlank(action) ? "complete this request" : action.trim();
        return botIdentity.name() + " was not able to " + safeAction + " due to: " + reason;
    }

    private static String normalizeWhitespace(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
