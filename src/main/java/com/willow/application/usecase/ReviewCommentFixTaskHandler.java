package com.willow.application.usecase;

import com.willow.application.service.WebhookTask;
import com.willow.application.service.WebhookTaskHandler;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
@ConditionalOnMissingBean(name = "commentFixHandler")
public class ReviewCommentFixTaskHandler implements WebhookTaskHandler {

    private final FixerService fixerService;

    public ReviewCommentFixTaskHandler(FixerService fixerService) {
        this.fixerService = Objects.requireNonNull(fixerService, "fixerService must not be null");
    }

    @Override
    public UseCaseType useCase() {
        return UseCaseType.COMMENT_FIX;
    }

    @Override
    public RunStatus handle(WebhookTask task) {
        return fixerService.fixReviewComment(task);
    }
}
