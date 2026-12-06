package com.willow.application.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.domain.port.out.ScmPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RulesLoaderService {

    private static final Logger LOGGER = LoggerFactory.getLogger(RulesLoaderService.class);
    private static final String RULES_PATH = ".autumn/rules.yaml";
    private static final String AGENTS_PATH = "AGENTS.md";
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);

    private final ScmPort scmPort;
    private final Clock clock;
    private final ObjectMapper yamlMapper;
    private final ConcurrentHashMap<String, CachedContext> cache = new ConcurrentHashMap<>();

    @Autowired
    public RulesLoaderService(ScmPort scmPort) {
        this(scmPort, Clock.systemUTC(), CACHE_TTL);
    }

    RulesLoaderService(ScmPort scmPort, Clock clock, Duration cacheTtl) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (cacheTtl.isNegative() || cacheTtl.isZero()) {
            throw new IllegalArgumentException("cacheTtl must be positive");
        }
        this.yamlMapper = new ObjectMapper(new YAMLFactory())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        this.cacheTtl = cacheTtl;
    }

    private final Duration cacheTtl;

    public RepositoryContext load(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalArgumentException("projectId must not be blank");
        }
        long now = clock.millis();
        CachedContext cached = cache.get(projectId);
        if (cached != null && now < cached.expiresAtMillis()) {
            return cached.context();
        }

        String defaultBranch = scmPort.getDefaultBranch(projectId);
        if (defaultBranch == null || defaultBranch.isBlank()) {
            throw new IllegalStateException("SCM returned no default branch for project " + projectId);
        }
        String rulesText = scmPort.getFileContent(projectId, RULES_PATH, defaultBranch).orElse(null);
        String agentsMd = scmPort.getFileContent(projectId, AGENTS_PATH, defaultBranch).orElse("");
        RepositoryRules rules = parseRules(projectId, rulesText);
        RepositoryContext context = new RepositoryContext(defaultBranch, rules, agentsMd);
        cache.put(projectId, new CachedContext(context, clock.millis() + cacheTtl.toMillis()));
        LOGGER.info("Loaded repository config: projectId={}, defaultBranch={}, rulesYaml={}, agentsMdChars={}",
                projectId, defaultBranch, rulesText != null ? "present" : "default", agentsMd.length());
        return context;
    }

    private RepositoryRules parseRules(String projectId, String content) {
        if (content == null || content.isBlank()) {
            return RepositoryRules.defaults();
        }
        try {
            RepositoryRules rules = yamlMapper.readValue(content, RepositoryRules.class);
            if (rules == null) {
                throw new IllegalArgumentException("Repository rules are empty");
            }
            return rules;
        } catch (IOException | RuntimeException exception) {
            throw new IllegalArgumentException(
                    "Failed to parse " + RULES_PATH + " for project " + projectId, exception);
        }
    }

    private record CachedContext(RepositoryContext context, long expiresAtMillis) {}
}
