package com.willow.application.rules;

import java.util.Objects;

public record RepositoryContext(String defaultBranch, RepositoryRules rules, String agentsMd) {

    public RepositoryContext {
        Objects.requireNonNull(defaultBranch, "defaultBranch must not be null");
        Objects.requireNonNull(rules, "rules must not be null");
        agentsMd = agentsMd == null ? "" : agentsMd;
    }
}
