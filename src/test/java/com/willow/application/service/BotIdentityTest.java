package com.willow.application.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BotIdentityTest {

    @Test
    void normalizesConfiguredIdentityForWorkflowIdentifiers() {
        BotIdentity identity = new BotIdentity("Team Helper");

        assertThat(identity.name()).isEqualTo("Team Helper");
        assertThat(identity.slug()).isEqualTo("team-helper");
        assertThat(identity.label("ready")).isEqualTo("team-helper::ready");
        assertThat(identity.branch("issue-42-123"))
                .isEqualTo("team-helper/issue-42-123");
        assertThat(identity.marker("summary")).isEqualTo("<!-- team-helper-summary -->");
    }
}
