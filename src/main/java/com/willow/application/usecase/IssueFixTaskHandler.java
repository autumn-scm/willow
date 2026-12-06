package com.willow.application.usecase;

import com.willow.application.service.WebhookTask;
import com.willow.application.service.WebhookTaskHandler;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
@ConditionalOnMissingBean(name = "issueFixHandler")
public class IssueFixTaskHandler implements WebhookTaskHandler {

    private final FixerService fixerService;

    public IssueFixTaskHandler(FixerService fixerService) {
        this.fixerService = Objects.requireNonNull(fixerService, "fixerService must not be null");
    }

    @Override
    public UseCaseType useCase() {
        return UseCaseType.ISSUE_FIX;
    }

    @Override
    public RunStatus handle(WebhookTask task) {
        return fixerService.fixIssue(task);
    }
}
