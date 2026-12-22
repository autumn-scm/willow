package com.willow.application.usecase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.GuardrailsService;
import com.willow.application.service.PromptInjectionGuard;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.UseCaseFailureNotifier;
import com.willow.application.service.WebhookTask;
import com.willow.application.service.WebhookTaskHandler;
import com.willow.domain.model.IssueDetails;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

@Service
@ConditionalOnMissingBean(name = "triageHandler")
public class TriageService implements WebhookTaskHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(TriageService.class);
    private static final String TEAM_PREFIX = "team::";
    private static final String TYPE_PREFIX = "type::";
    private static final String PRIORITY_PREFIX = "priority::";
    private final ScmPort scmPort;
    private final RulesLoaderService rulesLoader;
    private final PromptPipeline promptPipeline;
    private final ObjectMapper objectMapper;
    private final BotIdentity botIdentity;
    private final UseCaseFailureNotifier failureNotifier;
    private final PromptInjectionGuard injectionGuard;

    public TriageService(
            ScmPort scmPort,
            RulesLoaderService rulesLoader,
            PromptPipeline promptPipeline,
            ObjectMapper objectMapper,
            BotIdentity botIdentity) {
        this(scmPort, rulesLoader, promptPipeline, objectMapper, botIdentity,
                new UseCaseFailureNotifier(scmPort, new GuardrailsService((p, t, c) -> {}), botIdentity),
                new PromptInjectionGuard((p, t, c) -> {}));
    }

    @Autowired
    public TriageService(
            ScmPort scmPort,
            RulesLoaderService rulesLoader,
            PromptPipeline promptPipeline,
            ObjectMapper objectMapper,
            BotIdentity botIdentity,
            UseCaseFailureNotifier failureNotifier,
            PromptInjectionGuard injectionGuard) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.rulesLoader = Objects.requireNonNull(rulesLoader, "rulesLoader must not be null");
        this.promptPipeline = Objects.requireNonNull(promptPipeline, "promptPipeline must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.botIdentity = Objects.requireNonNull(botIdentity, "botIdentity must not be null");
        this.failureNotifier = Objects.requireNonNull(failureNotifier, "failureNotifier must not be null");
        this.injectionGuard = Objects.requireNonNull(injectionGuard, "injectionGuard must not be null");
    }

    @Override
    public UseCaseType useCase() {
        return UseCaseType.TRIAGE;
    }

    @Override
    public RunStatus handle(WebhookTask task) {
        Objects.requireNonNull(task, "task must not be null");
        if (task.useCase() != UseCaseType.TRIAGE) {
            throw new IllegalArgumentException("TriageService cannot handle " + task.useCase());
        }
        try {
            return doHandle(task);
        } catch (RuntimeException exception) {
            failureNotifier.notifyIssueFailure(
                    task.projectId(), task.targetIid(), "triage this issue", exception);
            throw exception;
        }
    }

    private RunStatus doHandle(WebhookTask task) {

        IssueDetails issue = scmPort.getIssue(task.projectId(), task.targetIid());
        RepositoryContext context = rulesLoader.load(task.projectId());
        RepositoryRules rules = context.rules();
        if (!rules.enabledUseCases().triage()) {
            LOGGER.info("Triage skipped (disabled in repository rules): projectId={}, issue=#{}",
                    task.projectId(), task.targetIid());
            return RunStatus.SKIPPED;
        }

        RepositoryRules.Triage triageRules = rules.triage();
        String description = injectionGuard.neutralize(issue.description(), task.projectId());
        String issueText = injectionGuard.neutralize(issue.title(), task.projectId()) + "\n" + description;
        String normalizedIssueText = issueText.toLowerCase(Locale.ROOT);
        Set<String> deterministicLabels = matchingRuleLabels(triageRules.rules(), normalizedIssueText);
        boolean hasDeterministicTeam = hasLabelWithPrefix(deterministicLabels, TEAM_PREFIX)
                || hasLabelWithPrefix(new LinkedHashSet<>(issue.labels() == null ? List.of() : issue.labels()),
                TEAM_PREFIX);
        boolean hasAcceptanceCriteria = containsHeading(description,
                triageRules.acceptanceCriteriaHeading());

        TriageClassification classification = null;
        if (!hasDeterministicTeam
                || (!hasAcceptanceCriteria && triageRules.autoDraftAcceptanceCriteria())) {
            ModelResponse response = promptPipeline.complete(new PromptInput(
                    UseCaseType.TRIAGE,
                    triageInstructions(triageRules.acceptanceCriteriaHeading()),
                    "gitlab_issue",
                    issueText,
                    task.projectId(),
                    "",
                    true,
                    512,
                    0.1
            ));
            classification = parseClassification(response.content());
        }

        // Labels already on the issue (set by a person or an earlier triage) are never doubled or contradicted.
        Set<String> existing = new LinkedHashSet<>(issue.labels() == null ? List.of() : issue.labels());
        Set<String> labelsToAdd = new LinkedHashSet<>();
        for (String label : deterministicLabels) {
            if (!(isPrefixed(label, TEAM_PREFIX) && hasLabelWithPrefix(existing, TEAM_PREFIX))
                    && !(isPrefixed(label, PRIORITY_PREFIX) && hasLabelWithPrefix(existing, PRIORITY_PREFIX))
                    && !(isPrefixed(label, TYPE_PREFIX) && hasLabelWithPrefix(existing, TYPE_PREFIX))) {
                labelsToAdd.add(label);
            }
        }
        if (hasLabelWithPrefix(existing, TEAM_PREFIX)) {
            hasDeterministicTeam = true;
        }
        if (!hasLabelWithPrefix(labelsToAdd, TEAM_PREFIX) && !hasLabelWithPrefix(existing, TEAM_PREFIX)) {
            addIfValid(labelsToAdd, classification == null ? null : classification.teamLabel(), TEAM_PREFIX);
            if (!hasLabelWithPrefix(labelsToAdd, TEAM_PREFIX)) {
                labelsToAdd.add(triageRules.defaultTeamLabel());
            }
        }
        if (!hasLabelWithPrefix(labelsToAdd, TYPE_PREFIX) && !hasLabelWithPrefix(existing, TYPE_PREFIX)) {
            addIfValid(labelsToAdd, classification == null ? null : classification.typeLabel(), TYPE_PREFIX);
        }
        if (!hasLabelWithPrefix(labelsToAdd, PRIORITY_PREFIX) && !hasLabelWithPrefix(existing, PRIORITY_PREFIX)) {
            addIfValid(labelsToAdd, classification == null ? null : classification.priorityLabel(), PRIORITY_PREFIX);
        }

        List<String> missingLabels = labelsToAdd.stream()
                .filter(label -> !issue.labels().contains(label))
                .toList();
        if (!missingLabels.isEmpty()) {
            scmPort.updateIssueLabels(task.projectId(), task.targetIid(), missingLabels, List.of());
        }

        boolean draftedAcceptanceCriteria = false;
        if (!hasAcceptanceCriteria
                && triageRules.autoDraftAcceptanceCriteria()
                && classification != null
                && !classification.hasAcceptanceCriteria()
                && !classification.suggestedAcceptanceCriteria().isEmpty()) {
            String draftMarker = botIdentity.marker("ac-draft");
            if (scmPort.hasIssueCommentContaining(task.projectId(), task.targetIid(), draftMarker)) {
                LOGGER.info("Acceptance criteria already drafted: projectId={}, issue=#{}",
                        task.projectId(), task.targetIid());
            } else {
            scmPort.postIssueComment(task.projectId(), task.targetIid(),
                    draftMarker + "\n" + acceptanceCriteriaComment(triageRules.acceptanceCriteriaHeading(),
                            classification.suggestedAcceptanceCriteria()));
            draftedAcceptanceCriteria = true;
            }
        }
        LOGGER.info("Triage completed: projectId={}, issue=#{}, mode={}, addedLabels={}, acDrafted={}",
                task.projectId(), task.targetIid(),
                classification != null ? "deterministic+llm" : "deterministic",
                missingLabels, draftedAcceptanceCriteria);
        return RunStatus.COMPLETED;
    }

    private static Set<String> matchingRuleLabels(List<RepositoryRules.TriageRule> rules, String issueText) {
        Set<String> labels = new LinkedHashSet<>();
        for (RepositoryRules.TriageRule rule : rules) {
            boolean matches = rule.ifKeywordsAny().stream()
                    .filter(keyword -> keyword != null && !keyword.isBlank())
                    .map(keyword -> keyword.toLowerCase(Locale.ROOT))
                    .anyMatch(issueText::contains);
            if (matches) {
                labels.addAll(rule.addLabels());
                if (rule.priority() != null && !rule.priority().isBlank()) {
                    String priority = rule.priority().trim();
                    labels.add(priority.startsWith(PRIORITY_PREFIX) ? priority : PRIORITY_PREFIX + priority);
                }
            }
        }
        return labels;
    }

    private static boolean containsHeading(String description, String heading) {
        return description != null && heading != null && !heading.isBlank()
                && description.toLowerCase(Locale.ROOT).contains(heading.toLowerCase(Locale.ROOT));
    }

    private static boolean isPrefixed(String label, String prefix) {
        return label != null && label.toLowerCase(Locale.ROOT).startsWith(prefix);
    }

    private static boolean hasLabelWithPrefix(Set<String> labels, String prefix) {
        return labels.stream().anyMatch(label -> label != null
                && label.toLowerCase(Locale.ROOT).startsWith(prefix));
    }

    private static void addIfValid(Set<String> labels, String label, String expectedPrefix) {
        if (label == null) {
            return;
        }
        String normalized = label.trim();
        if (normalized.startsWith(expectedPrefix)
                && normalized.length() > expectedPrefix.length()
                && normalized.chars().noneMatch(Character::isISOControl)
                && normalized.indexOf(',') < 0) {
            labels.add(normalized);
        }
    }

    private TriageClassification parseClassification(String content) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Triage model returned an empty classification");
        }
        try {
            JsonNode json = ModelJson.parse(objectMapper, content);
            if (json == null || !json.isObject()) {
                throw new IllegalArgumentException("Triage model response must be a JSON object");
            }
            JsonNode criteria = json.path("suggestedAcceptanceCriteria");
            List<String> suggestions = new ArrayList<>();
            if (criteria.isArray()) {
                for (JsonNode item : criteria) {
                    if (item.isTextual() && !item.asText().isBlank()) {
                        suggestions.add(item.asText().trim());
                    }
                }
            } else if (!criteria.isMissingNode() && !criteria.isNull()) {
                throw new IllegalArgumentException("suggestedAcceptanceCriteria must be a JSON array");
            }
            return new TriageClassification(
                    textValue(json, "teamLabel"),
                    textValue(json, "typeLabel"),
                    textValue(json, "priorityLabel"),
                    json.path("hasAcceptanceCriteria").asBoolean(false),
                    List.copyOf(suggestions));
        } catch (IOException exception) {
            throw new IllegalArgumentException("Triage model returned invalid JSON", exception);
        }
    }

    private static String textValue(JsonNode json, String field) {
        JsonNode value = json.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static String triageInstructions(String acceptanceCriteriaHeading) {
        return """
                Classify this issue using the supplied title and description. Return only a JSON object with exactly
                these fields: teamLabel, typeLabel, priorityLabel, reasoning, hasAcceptanceCriteria,
                suggestedAcceptanceCriteria. Labels must use their respective team::, type::, or priority:: prefix;
                use null when a label cannot be determined. Do not invent repository facts.
                If acceptance criteria are missing, suggest concise, testable criteria as an array of strings.
                Set hasAcceptanceCriteria according to whether the issue description already contains the heading
                %s. Never claim suggested criteria already exist.
                """.formatted(acceptanceCriteriaHeading);
    }

    private String acceptanceCriteriaComment(String heading, List<String> criteria) {
        StringBuilder comment = new StringBuilder(botIdentity.name())
                .append(" drafted acceptance criteria for human review:\n\n")
                .append(heading)
                .append('\n');
        for (String criterion : criteria) {
            comment.append("- ").append(criterion).append('\n');
        }
        return comment.append("\nPlease review and copy or edit these criteria in the issue description. "
                + "After confirming them, add the `")
                .append(botIdentity.label("ready"))
                .append("` label to authorize automated fixing.")
                .toString();
    }

    private record TriageClassification(
            String teamLabel,
            String typeLabel,
            String priorityLabel,
            boolean hasAcceptanceCriteria,
            List<String> suggestedAcceptanceCriteria) {}
}
