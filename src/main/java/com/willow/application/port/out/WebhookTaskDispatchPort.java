package com.willow.application.port.out;

import com.willow.application.service.WebhookTask;
import com.willow.domain.model.RunStatus;

public interface WebhookTaskDispatchPort {

    void dispatch(WebhookTask task, TaskExecution execution);

    @FunctionalInterface
    interface TaskExecution {
        RunStatus run();
    }
}
