# Willow Standalone Implementation Plan (Java)

## 1. Executive Summary & Architectural Principles

**Goal:** Build **Willow**, an SCM-agnostic, AI-assisted development workflow engine in Java for Colruyt's self-hosted GitLab environment. Willow will operate **completely standalone**, interacting directly with GitLab (and optionally Jira) via APIs without relying on Fir (workspaces) or Aspen (agent-native SCM).

### Core Design Principles (from Colruyt Brief & Design Doc)

1. **Hexagonal Architecture (Ports & Adapters):** Core domain logic must never depend on GitLab, Jira, or specific AI vendor SDKs (e.g., no Anthropic/OpenAI vendor lock-in). Everything goes through clean interfaces (`ScmPort`, `TrackerPort`, `ModelPort`).

2. **Cheapest-First Execution:** Prioritize deterministic code, regex/AST parsers, and fixed rules (`.autumn/rules.yaml`) before invoking an LLM. Use small/cheap decision models for classification, reserving capable LLMs only for complex reasoning or code generation.

3. **Cost & Token Transparency:** Track every token, latency metric, and API cost per job, MR, and project. Enforce per-job token/cost budgets.

4. **Security & Guardrails Built-In:** Redact secrets and PII before any prompt leaves the boundary. Treat all issue descriptions, MR diffs, and comments as untrusted input (prompt injection defense).

5. **Resilient Event-Driven Orchestration:** Queue incoming webhooks immediately, deduplicate by event ID, and persist job state after every step so jobs survive restarts/crashes.

## 2. Recommended Tech Stack (Modern Enterprise Java)

* **Language & Runtime:** **Java 25 (LTS)** (Eclipse Temurin) — leverages Virtual Threads without `synchronized` pinning, Structured Concurrency, and Scoped Values for lightweight concurrent I/O across webhooks, GitLab API calls, and LLM requests, with long-term free OpenJDK support through 2030+.

* **Framework:** **Spring Boot 4.2** (Spring Framework 7.1, Web, Data JPA, Validation, Actuator) — provides OSS support through December 2027, ideal for the March 2027 MVP and long-term Colruyt maintenance.

* **Database & Queueing:** **PostgreSQL 18** + Flyway + DB-backed durable job queue (e.g., JobRunr or transactional outbox with `SKIP LOCKED`) — utilizes native `uuidv7()` for time-ordered primary keys without index fragmentation, asynchronous I/O, and optional `pgvector` support for duplicate issue detection.

* **AI Abstraction:** Custom `ModelPort` interface backed by **Spring AI** or **LangChain4j** (configured strictly via generic OpenAI-compatible HTTP endpoints and Ollama for local models—avoiding proprietary vendor SDKs).

* **Configuration & Rules Parsing:** Jackson YAML (`jackson-dataformat-yaml`) for `.autumn/rules.yaml` + Markdown parser for `AGENTS.md`.

* **Security Scanners (CLI wrappers for Use Case 6):** Semgrep, Gitleaks, Trivy / OWASP Dependency-Check invoked via `ProcessBuilder` on checked-out/fetched diffs.

* **Observability:** Micrometer + OpenTelemetry (OTLP exporter for Colruyt's Grafana/Kibana) + lightweight built-in dashboard (Thymeleaf/HTMX or React SPA served statically).

## 3. Project Structure (Hexagonal Layout)

```
willow/
├── pom.xml / build.gradle
└── src/main/java/com/willow/
    ├── domain/
    │   ├── model/          # Job, Event, MergeRequest, Issue, Diff, RuleSet, AuditTrace
    │   ├── port/
    │   │   ├── in/         # WebhookUseCase, TriggerJobUseCase, DashboardQueryUseCase
    │   │   └── out/        # ScmPort, TrackerPort, ModelPort, StateRepositoryPort, SecurityScannerPort
    │   └── service/        # Orchestrator, GuardrailsService, PromptPipeline, RuleEngine
    ├── application/
    │   └── usecase/        # TriageService, ReviewService, StandaloneFixerService, PipelineFixService, SecurityCheckService
    └── adapter/
        ├── in/
        │   ├── web/        # GitLabWebhookController, JiraWebhookController, DashboardController
        │   └── worker/     # DurableJobWorker (executes queued orchestrator steps on Virtual Threads)
        └── out/
            ├── scm/        # GitLabAdapter (MVP), GitHubAdapter (future)
            ├── tracker/    # JiraAdapter, GitLabIssuesAdapter
            ├── model/      # HttpOpenAiCompatibleAdapter, LocalOllamaAdapter, ModelRouter
            ├── scanner/    # SemgrepAdapter, GitleaksAdapter, TrivyAdapter
            └── persistence/# PostgresJobRepository, KpiMetricsRepository

```

## 4. Step-by-Step Implementation Plan

### Phase 1: Foundation, Ports & Durable Orchestrator (Weeks 1–2)

**Objective:** Stand up the core Java 25 / Spring Boot 4.2 skeleton, webhook ingestion, PostgreSQL 18 persistence, and hexagonal ports.

1. **Initialize Project & Schema:**

   * Set up Spring Boot 4.2 + Java 25 + PostgreSQL 18 + Flyway migrations.

   * Create core tables using native PostgreSQL 18 `uuidv7()` primary keys: `webhook_events` (deduplication), `jobs` (state machine), `job_steps` (crash recovery & audit trail), `rules_cache`, and `kpi_metrics` (tokens, cost, latency, outcomes).

2. **Define Core Ports (`domain/port/out`):**

   * `ScmPort`: Methods for `getIssue`, `updateIssueLabels`, `getMergeRequest`, `getMrDiff`, `postMrComment`, `postInlineComment`, `createBranch`, `commitFiles`, `createMergeRequest`, `getPipelineJobLog`, `getFileContent`.

   * `TrackerPort`: Methods for `getWorkItem`, `linkMergeRequest`, `updateStatus`, `getAcceptanceCriteria`.

   * `ModelPort`: `ModelResponse complete(PromptRequest request)` returning text, input/output token counts, model name, and estimated cost.

3. **Build Event Intake & Deduplication (`WebhookController`):**

   * Expose `POST /api/webhooks/gitlab` (validating `X-Gitlab-Token`) and `POST /api/webhooks/jira`.

   * Extract unique event/delivery IDs; drop duplicates immediately (`200 OK`).

   * Persist raw payload into `webhook_events` and enqueue a `Job` before returning HTTP `202 Accepted`.

4. **Build the Step-Based Orchestrator:**

   * Implement a state machine (`PENDING` -> `TRIAGING` / `REVIEWING` / `FIXING` / `COMPLETED` / `FAILED` / `BUDGET_EXCEEDED`).

   * Save checkpoint state to PostgreSQL 18 after every step so interrupted jobs resume cleanly.

   * Enforce per-job token and cost caps defined in config.

### Phase 2: Rules Engine, Guardrails & Prompt Pipeline (Week 3)

**Objective:** Implement Colruyt's strict requirements on cost-efficiency, deterministic rules, and enterprise security.

1. **Repo Rules Loader (`RulesConfigService`):**

   * Fetch `.autumn/rules.yaml` and `AGENTS.md` from the target GitLab repository via `ScmPort` (with short TTL caching).

   * Parse deterministic rules: label mappings, team assignments, risk-score thresholds, excluded paths (e.g., `*.lock`, `generated/**`), draft MR skip flags, and per-use-case model preferences.

   * Implement static rule evaluators (e.g., forbidden imports, file path patterns, license checks) in pure Java—**zero AI calls**.

2. **Guardrails Engine (`GuardrailsService`):**

   * **Pre-LLM Redaction:** Regex + entropy-based scanner to strip API keys, passwords, tokens, and PII (emails, internal IPs, employee IDs) from diffs, logs, and issues before building prompts. Maintain a redaction map to re-hydrate safe references if needed, never sending secrets to models.

   * **Prompt Injection Defense:** Wrap untrusted user input (issue bodies, MR descriptions, review comments) in strict XML delimiters (`<untrusted_user_content>`) with system-level instructions to ignore directives embedded inside user data.

3. **Model Router & Adapters (`adapter/out/model`):**

   * Implement `OpenAiCompatibleModelAdapter` (works with vLLM, LiteLLM, Azure, OpenAI, Anthropic proxies) and `OllamaModelAdapter` (local models).

   * Build `ModelRouter` to select the configured model per task (e.g., cheap/local model for triage classification and log summaries; stronger model for code fixes and high-risk reviews).

### Phase 3: Use Case 1 — Issue Triage (Week 4)

**Objective:** Deliver immediate value on GitLab issues (noted by Colruyt as an area needing adoption).

1. **Deterministic First Pass:**

   * Triggered on `Issue Hook` (`open` / `update`).

   * Apply keyword, component path, and author-team rules from `.autumn/rules.yaml` to assign initial `team::*`, `priority::*`, and `type::*` labels.

2. **AI Classification & Acceptance Criteria Check (Only When Unsure):**

   * If deterministic rules leave team/priority unset or ambiguous, call a lightweight/local classification model via `PromptPipeline`.

   * Check if clear acceptance criteria exist; if missing, post a helpful comment drafting suggested acceptance criteria for a human to confirm ("Intent up front").

3. **Audit & State:**

   * Record reasoning ("why this label") in `job_steps` and update the GitLab issue via `ScmPort`.

### Phase 4: Use Case 3 & 6 — MR Review, Summary & Security Check (Weeks 5–6)

**Objective:** Automated MR summaries, risk labeling, inline code reviews, and open-source security scanning (replacing paid GitLab Ultimate features).

1. **Pre-Flight Checks & Risk Scoring:**

   * Triggered on `Merge Request Hook` (`open`, `update` on new push) if not a Draft MR.

   * Filter out excluded paths (`lockfiles`, generated code).

   * Compute **Risk Score & Label** (`risk::low`, `risk::medium`, `risk::high`) using deterministic rules (lines changed, critical packages touched, DB migrations, security-sensitive files). Skip AI review if only docs/lockfiles changed.

2. **MR Summary & Jira Sync:**

   * Gather commit messages, filtered diff, and linked Jira acceptance criteria (`TrackerPort`).

   * Make one cheap LLM call to generate a structured MR description (**What, Why, Risks, Test Evidence**), update the MR description if empty/templated, and link/update the Jira ticket status.

3. **Rule-Based & AI Code Review:**

   * Run fixed team rules (naming conventions, forbidden imports) first in Java.

   * Build prompt combining `AGENTS.md`, written rules, acceptance criteria, and diff.

   * Parse structured JSON review findings from the LLM and post inline diff comments via `ScmPort` (filtering out low-confidence nitpicks).

4. **Standalone Security Check (Use Case 6):**

   * Fetch changed files and dependency manifests (`pom.xml`, `build.gradle`, `package.json`) into a temporary workspace directory.

   * Run **Gitleaks** (secrets), **Semgrep** (SAST), and **Trivy / OWASP Dependency-Check** (CVEs).

   * **Crucial Rule:** Never send detected secret values to the LLM—only file path, line number, and rule ID.

   * For each finding, invoke one cheap model call to explain the risk in plain language and suggest a safe patch, posting as an MR comment.

### Phase 5: Use Cases 2, 4 & 5 — Standalone Fixing & Pipeline Failure Analysis (Weeks 7–8)

**Objective:** Enable Willow to generate code patches directly via GitLab APIs without Fir or Aspen.

1. **Standalone Code Fixer (`StandaloneFixerService`):**

   * **Triggers:**

     * Issue labeled `willow::ready` (with human-approved acceptance criteria).

     * `@willow` mention in an MR review comment thread requesting a change.

     * Build/test failure handed off from Pipeline Fix.

   * **Execution (Without Fir/Aspen):**

     * Fetch relevant files and repository context (`AGENTS.md`, target files, related tests) via `ScmPort`.

     * Prompt the configured coding model to output structured file edits or unified diffs.

     * Validate generated code against static rules and `GuardrailsService` (no leaked secrets/forbidden imports).

     * **For Issues:** Create branch `willow/issue-<id>`, commit changes via GitLab Repository Files API, and open a Merge Request referencing the issue.

     * **For MR Review Threads:** Commit the fix directly onto the existing MR source branch and reply in the thread with a summary of the change.

2. **Pipeline Failure Analyzer (`PipelineFixService` - Use Case 5):**

   * Triggered on GitLab `Pipeline Hook` (`failed` status on an MR).

   * Download failed job logs via `ScmPort`.

   * **Deterministic Log Trimming:** Use a Java log parser to extract stack traces, compiler errors, and failing JUnit/Maven/Gradle assertions—**never send the entire raw log to an LLM**.

   * Summarize root cause with a cheap model and post a concise comment on the MR.

   * Optionally trigger `StandaloneFixerService` if the failure is a clear compilation or unit test error within configured retry limits.

### Phase 6: KPI Dashboard, OpenTelemetry & Colruyt Pilot Rollout (Weeks 9–10)

**Objective:** Provide full cost/quality visibility and validate against Colruyt's targets.

1. **Metrics & Dashboard (`DashboardController`):**

   * Expose aggregated KPIs per MR, per project, and per week:

     * Token consumption & cost per job / per merged fix.

     * Triage accuracy (tracking human overrides of Willow labels).

     * Review usefulness (tracking resolved vs. dismissed Willow comments).

     * Fix acceptance rate & guardrail redaction counts.

   * Build a clean web view (overview + drill-down per job trace) and export OpenTelemetry metrics for Colruyt's Grafana/Kibana.

2. **Pilot Deployment & Evaluation:**

   * Containerize Willow (`Dockerfile` with Eclipse Temurin 25 JRE + Semgrep/Gitleaks/Trivy binaries).

   * Deploy on Colruyt's internal infrastructure connected to one pilot Java GitLab repository.

   * Tune `.autumn/rules.yaml` thresholds, compare costs/quality against baseline metrics, and verify zero secret leaks.

## 5. Key Trade-Offs & Mitigations (Standalone Mode)

| Capability | With Fir & Aspen (Full Suite) | Standalone Willow (This Plan) | Mitigation in Standalone Mode | 
| ----- | ----- | ----- | ----- | 
| **Test Execution** | Isolated CoW sandbox runs full test suite before MR creation. | Willow commits via GitLab API; **GitLab CI** runs tests. | Leverage GitLab CI pipelines on `willow/*` branches + Use Case 5 (Pipeline Fix) to self-correct test failures. | 
| **Parallel Agents** | Aspen merge queues + CoW workspaces isolate concurrent edits. | Standard Git branches per issue (`willow/issue-<id>`). | Limit to 1 active Willow job per issue/MR using PostgreSQL 18 row locks (`SELECT FOR UPDATE`). | 
| **Security Scans** | Runs inside Fir sandbox on every patch. | Runs in a temporary directory inside Willow container on MR diff. | Clean up temp directories immediately in `finally` blocks; scope scans to changed + build files for speed. | 