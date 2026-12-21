package com.willow.application.service;

import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.PipelineEvidence;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.port.out.ScmPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The evidence block every agent merge request carries: tests and checks as the project's CI pipeline
 * reported them, and time, cost and memory as Willow's own run measured them.
 * <p>
 * The block sits in the MR description between hidden markers. The CI part is written as "waiting" when the MR
 * is opened and replaced when the pipeline finishes; the run part is replaced whenever Willow commits again.
 */
public class EvidenceService {

    private static final Logger LOGGER = LoggerFactory.getLogger(EvidenceService.class);
    private static final int MAX_CHECKS_LISTED = 12;
    private static final double MEBIBYTE = 1024.0 * 1024.0;

    private final ScmPort scmPort;
    private final BotIdentity botIdentity;

    public EvidenceService(ScmPort scmPort, BotIdentity botIdentity) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.botIdentity = Objects.requireNonNull(botIdentity, "botIdentity must not be null");
    }

    /**
     * The description with its evidence block set to this run's time, cost and memory. An existing block keeps
     * the CI results it has; a description without one gets a block that waits for the pipeline.
     */
    public String withRunEvidence(String description) {
        String text = description == null ? "" : description;
        Matcher existing = block().matcher(text);
        String ciPart = ciWaiting();
        if (existing.find()) {
            Matcher ci = ciSection().matcher(existing.group());
            if (ci.find()) {
                ciPart = ci.group();
            }
            return text.substring(0, existing.start()) + render(ciPart) + text.substring(existing.end());
        }
        return appendBlock(text, render(ciPart));
    }

    /**
     * Writes what the pipeline reported into the evidence block of a Willow merge request. Other merge requests
     * are left alone, and so is one whose pipeline cannot be read.
     */
    public void refreshCi(String projectId, String mrIid, String pipelineId) {
        LOGGER.info("Refreshing evidence: projectId={}, mr=!{}, pipeline={}", projectId, mrIid, pipelineId);
        MergeRequestDetails mr = scmPort.getMergeRequest(projectId, mrIid);
        if (mr.sourceBranch() == null || !mr.sourceBranch().startsWith(botIdentity.slug() + "/")) {
            LOGGER.info("Evidence not refreshed (not a {} merge request): projectId={}, mr=!{}, sourceBranch={}",
                    botIdentity.name(), projectId, mrIid, mr.sourceBranch());
            return;
        }
        PipelineEvidence evidence = scmPort.getPipelineEvidence(projectId, pipelineId).orElse(null);
        if (evidence == null) {
            LOGGER.info("Evidence not refreshed (pipeline not readable): projectId={}, mr=!{}, pipeline={}",
                    projectId, mrIid, pipelineId);
            return;
        }
        String ciPart = ciSection(evidence);
        String description = mr.description() == null ? "" : mr.description();
        Matcher existing = block().matcher(description);
        String updated;
        if (existing.find()) {
            Matcher ci = ciSection().matcher(existing.group());
            String blockText = ci.find()
                    ? existing.group().substring(0, ci.start()) + ciPart + existing.group().substring(ci.end())
                    : render(ciPart);
            updated = description.substring(0, existing.start()) + blockText + description.substring(existing.end());
        } else {
            updated = appendBlock(description, renderCiOnly(ciPart));
        }
        if (updated.equals(description)) {
            LOGGER.info("Evidence already up to date: projectId={}, mr=!{}, pipeline={}", projectId, mrIid,
                    pipelineId);
            return;
        }
        scmPort.updateMergeRequest(projectId, mrIid, updated, java.util.List.of(), java.util.List.of());
        LOGGER.info("Evidence updated: projectId={}, mr=!{}, pipeline={}, status={}, hadBlock={}, tests={}, jobs={}",
                projectId, mrIid, pipelineId, evidence.status(), description.contains(open()),
                evidence.tests().isPresent(), evidence.jobs().size());
    }

    private String render(String ciPart) {
        return open() + "\n### Evidence\n\n" + ciPart + "\n\n" + runSection() + "\n" + close();
    }

    private String renderCiOnly(String ciPart) {
        return open() + "\n### Evidence\n\n" + ciPart + "\n" + close();
    }

    private String runSection() {
        String time = "not measured";
        String cost = "not measured";
        if (RunBudgetContext.CURRENT.isBound()) {
            RunBudgetContext budget = RunBudgetContext.CURRENT.get();
            time = seconds(budget.elapsedMillis());
            cost = String.format(Locale.ROOT, "€%.4f (%d tokens in, %d out%s)", budget.costEur(),
                    budget.tokensInput(), budget.tokensOutput(), budget.modelsUsed().isEmpty() ? ""
                            : "; " + budget.modelsUsed().stream().sorted().collect(Collectors.joining(", ")));
        }
        Runtime runtime = Runtime.getRuntime();
        double usedMb = (runtime.totalMemory() - runtime.freeMemory()) / MEBIBYTE;
        double maxMb = runtime.maxMemory() / MEBIBYTE;
        return "- **Time:** " + time + " (" + botIdentity.name() + " run)\n"
                + "- **Cost:** " + cost + "\n"
                + String.format(Locale.ROOT, "- **Memory:** %.0f MB heap in use of %.0f MB at publish (%s JVM)",
                        usedMb, maxMb, botIdentity.name());
    }

    private String ciWaiting() {
        return ciOpen() + "\n- **Tests:** waiting for the CI pipeline\n- **Checks:** waiting for the CI pipeline\n"
                + ciClose();
    }

    private String ciSection(PipelineEvidence evidence) {
        String pipeline = "pipeline #" + evidence.pipelineId() + " " + evidence.status();
        if (evidence.webUrl() != null && !evidence.webUrl().isBlank()) {
            pipeline = "[" + pipeline + "](" + evidence.webUrl() + ")";
        }
        String tests = evidence.tests()
                .map(summary -> summary.total() == 0
                        ? "the pipeline's test report is empty"
                        : "%d run, %d passed, %d failed, %d skipped%s".formatted(summary.total(), summary.success(),
                                summary.failed(), summary.skipped(),
                                summary.errored() > 0 ? ", " + summary.errored() + " errored" : ""))
                .orElse("the pipeline published no test report");
        String checks = evidence.jobs().isEmpty()
                ? "no jobs reported"
                : evidence.jobs().stream().limit(MAX_CHECKS_LISTED)
                        .map(job -> icon(job) + " " + clean(job.name()))
                        .collect(Collectors.joining(" · "))
                        + (evidence.jobs().size() > MAX_CHECKS_LISTED
                        ? " · and " + (evidence.jobs().size() - MAX_CHECKS_LISTED) + " more" : "");
        return ciOpen() + "\n- **Tests:** " + tests + "\n- **Checks:** " + checks + " (" + pipeline + ")\n"
                + ciClose();
    }

    private static String icon(PipelineEvidence.Job job) {
        return switch (job.status() == null ? "" : job.status().toLowerCase(Locale.ROOT)) {
            case "success" -> "✅";
            case "failed" -> job.allowFailure() ? "⚠️" : "❌";
            case "running", "pending", "created", "waiting_for_resource", "preparing" -> "⏳";
            case "skipped", "canceled", "manual" -> "⏭️";
            default -> "❔";
        };
    }

    /** Job names come from the project's CI configuration; keep them to one harmless line. */
    private static String clean(String name) {
        String text = name == null ? "" : name.replaceAll("[\\p{Cntrl}|<>`\\[\\]]", " ").strip();
        return text.length() > 40 ? text.substring(0, 40) + "…" : text;
    }

    private static String seconds(long millis) {
        return millis < 60_000 ? "%.1f s".formatted(millis / 1000.0)
                : "%d min %d s".formatted(millis / 60_000, (millis % 60_000) / 1000);
    }

    private static String appendBlock(String description, String block) {
        return description.isBlank() ? block : description.stripTrailing() + "\n\n" + block;
    }

    private String open() {
        return "<!-- " + botIdentity.slug() + "-evidence -->";
    }

    private String close() {
        return "<!-- /" + botIdentity.slug() + "-evidence -->";
    }

    private String ciOpen() {
        return "<!-- " + botIdentity.slug() + "-evidence-ci -->";
    }

    private String ciClose() {
        return "<!-- /" + botIdentity.slug() + "-evidence-ci -->";
    }

    private Pattern block() {
        return Pattern.compile(Pattern.quote(open()) + ".*?" + Pattern.quote(close()), Pattern.DOTALL);
    }

    private Pattern ciSection() {
        return Pattern.compile(Pattern.quote(ciOpen()) + ".*?" + Pattern.quote(ciClose()), Pattern.DOTALL);
    }
}
