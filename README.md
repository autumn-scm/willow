# Willow

Willow is a standalone Java service that automates selected software-engineering
workflows on GitLab. It can triage issues, propose issue fixes, review merge
requests, respond to review-comment requests, summarize failed pipelines, and
run security scans. Jira integration is optional.

Willow is designed for self-hosted GitLab and does not require GitLab Duo, an
external database server, or a separate worker service. It uses SQLite for
webhook deduplication, pipeline-fix attempt counts, and run/KPI metrics. Model
providers and routes are configurable; the checked-in defaults use local Ollama.

## What Willow does

- **Issue triage:** Applies repository keyword rules first, then uses a model
  when it still needs a team classification or needs to draft acceptance
  criteria. It adds labels and asks a human to confirm suggested criteria.
- **Issue fixing:** An issue labeled `<bot-slug>::ready` can trigger a proposed
  fix. Willow creates a branch and merge request; it does not merge changes.
- **Merge request review:** Calculates a risk label, adds a summary, checks
  configured forbidden imports, and can post AI-generated inline findings.
- **Review-comment fixes:** A mention of the configured bot identity in an MR
  discussion can trigger a proposed fix. Willow creates a separate branch and
  proposal MR instead of changing the original source branch directly.
- **Pipeline failures:** Summarizes extracted compilation/test failures. For
  eligible Willow branches or MRs carrying the bot's `auto-fix-ci` label, it
  can attempt a bounded fix for compilation or test failures.
- **Security checks:** Runs Semgrep, Gitleaks, and Trivy against changed files
  and reports findings on the MR.
- **Optional Jira:** During MR review, can look up linked work items, retrieve
  acceptance criteria, and link the MR.

Work is dispatched asynchronously per target. Repeated webhook deliveries and
duplicate work for the same issue, MR commit, note, or pipeline are deduplicated.
The bot does not merge MRs automatically. Each run has token, EUR cost, and
elapsed-time budgets. OpenTelemetry traces include the run and every model/tool
port call, including an explicit reason when a budget stops a run. Secrets and
PII are redacted before prompts are sent, and external GitLab content is treated
as untrusted input.

## Architecture

Willow runs as one Spring Boot service with Java 25 virtual threads. Its
application and domain logic are separated from inbound webhook/dashboard
controllers and outbound GitLab, Jira, model-provider, scanner, and SQLite
adapters. Git operations use the GitLab REST API; SQLite is embedded, so no
database server or separate job runner is required. Each webhook starts an
atomic task, while SQLite retains deduplication, bounded pipeline-fix counts,
and metrics across restarts.

For the full technical design (module boundaries, storage schema, ports, prompt
pipeline, and use-case specifications), see the
[technical design document](docs/willow_design.md) (`docs/willow_design.md`).

## Requirements

- Java 25 for running/building locally, or Docker with Compose for the container.
- A GitLab instance reachable by Willow and a GitLab API token with permission
  to read projects/issues/MRs and create the labels, comments, branches, commits,
  and MRs required by the enabled workflows (normally the token needs GitLab's
  `api` scope).
- An LLM provider reachable from Willow. By default this is Ollama with
  `qwen2.5-coder:3b`; alternatively configure an OpenAI-compatible provider.
- For security checks, Semgrep, Gitleaks, and Trivy must be installed and on
  `PATH` when running outside the supplied container. Docker installs them.

## Quick start: local development

1. Copy `.env.example` to `.env`. Fill in at least `GITLAB_PRIVATE_TOKEN` and
   one webhook authentication secret (`GITLAB_WEBHOOK_SECRET` or
   `GITLAB_WEBHOOK_SIGNING_TOKEN`). Configure the model endpoint as needed. For
   the default local model, install Ollama and pull it:

    ```powershell
    ollama pull qwen2.5-coder:3b
    ```

2. Ensure Java 25 is available, then run Willow from the repository root:

    ```powershell
    .\mvnw.cmd spring-boot:run
    ```

3. Run tests with:

    ```powershell
    .\mvnw.cmd test
    ```

Spring imports `.env` as a Java properties file from the current working
directory. Use plain `KEY=value` entries without quotes; quotes can become part
of a property's value. Do not commit `.env` or put real credentials in
`.env.example`.

The local database defaults to `./data/willow.db`. Keep that file in persistent
storage if its webhook-deduplication history and metrics must survive restarts.

## Run with Docker Compose

1. Copy `.env.example` to `.env` and configure the GitLab credentials and
   webhook authentication described below.
2. Build and start:

    ```powershell
    docker compose up --build -d
    ```

3. Check startup and health:

    ```powershell
    docker compose ps
    docker compose logs -f willow
    ```

The container listens on port `8080`. Compose persists SQLite in the
`willow-data` volume and Trivy's vulnerability database cache in
`willow-trivy-cache`. It points Ollama at the Docker host's port `11434`; adjust
`OLLAMA_BASE_URL` in `compose.yaml` if Ollama is hosted elsewhere. Trivy needs
internet access to refresh its vulnerability database; Semgrep's automatic
rules may also need network access.

Stop Willow without deleting its data:

```powershell
docker compose down
```

Removing the `willow-data` volume deletes the SQLite database and its metrics.
Back it up before removing the volume if you need to retain that data.

The image includes Java 25, Semgrep, Gitleaks, and Trivy. It runs as a
non-root user and has a Docker health check at `/actuator/health`.

## GitLab setup

### API access

Set `GITLAB_BASE_URL` to the GitLab API root (`https://gitlab.com/api/v4` for
GitLab.com) and `GITLAB_PRIVATE_TOKEN` to a token authorized for the projects
Willow will handle. Use the narrowest token scope and project access possible;
the token must permit the GitLab API actions required by the workflows you
enable.

### Webhook endpoint and authentication

Configure a project or group webhook with this URL:

```text
https://<willow-host>/api/webhooks/gitlab
```

The endpoint accepts GitLab JSON webhooks and validates one of these
authentication methods:

- **Signing secret:** Set `GITLAB_WEBHOOK_SIGNING_TOKEN` to the `whsec_...`
  signing secret configured for the GitLab webhook. Willow validates the
  standard `webhook-id`, `webhook-timestamp`, and `webhook-signature` HMAC
  headers and rejects signatures older than five minutes.
- **Secret token:** Set `GITLAB_WEBHOOK_SECRET` to the webhook secret token.
  Willow compares it with the `X-Gitlab-Token` header using a
  constant-time comparison.

When a webhook includes a signature header, Willow validates the signature;
it does not fall back to the secret-token header if that signature is invalid.
Keep webhook secrets private. Use HTTPS between GitLab and Willow.

Enable the webhook event types needed for your workflows:

| GitLab event     | Willow behavior                                                                                            |
| ---------------- | ---------------------------------------------------------------------------------------------------------- |
| Issues           | Triage on issue open and relevant updates; issue fixing when the bot's `ready` label is newly applied.     |
| Merge requests   | Review and security scan on open/reopen and updates that include a new revision.                           |
| Comments / notes | Review-comment fix when a new MR discussion note mentions the bot identity.                                |
| Pipeline events  | Failure summary for failed pipelines associated with an MR or a branch that can be resolved to an open MR. |

Willow ignores webhooks authored by the configured bot username. Issue label-only
updates do not retrigger triage. Mention and ready-label values are based on
`WILLOW_BOT_NAME`; see [Bot identity](#bot-identity-and-generated-names).

For local testing, expose port `8080` through a public HTTPS tunnel and configure
GitLab with its HTTPS URL. For example, run `ngrok http 8080` in a separate
terminal and use the resulting URL ending in `/api/webhooks/gitlab`.

## Configuration

### Environment variables (`.env`)

All application environment-variable placeholders are listed in
[`.env.example`](.env.example). Defaults below match
[`application.yml`](src/main/resources/application.yml). Blank values mean a
feature/credential is unset unless noted.

| Variable                         | Default                            | Purpose                                                                                                             |
| -------------------------------- | ---------------------------------- | ------------------------------------------------------------------------------------------------------------------- |
| `WILLOW_DB_PATH`                 | `./data/willow.db`                 | SQLite database file. In Compose it is set to `/data/willow.db` on the persistent volume.                           |
| `WILLOW_BOT_NAME`                | `Willow`                           | Display name and source for generated workflow identifiers.                                                         |
| `WILLOW_TEMP_DIR`                | `/tmp/willow-workspaces`           | Parent directory for temporary security-scan workspaces; Compose sets this inside the container.                    |
| `GITLAB_BASE_URL`                | `https://gitlab.com/api/v4`        | GitLab API root, including `/api/v4`.                                                                               |
| `GITLAB_PRIVATE_TOKEN`           | _(empty)_                          | Token used for GitLab REST API requests.                                                                            |
| `GITLAB_WEBHOOK_SECRET`          | _(empty)_                          | Optional legacy `X-Gitlab-Token` webhook secret.                                                                    |
| `GITLAB_WEBHOOK_SIGNING_TOKEN`   | _(empty)_                          | Optional `whsec_...` key for signed GitLab webhooks.                                                                |
| `GITLAB_BOT_USERNAME`            | _(empty)_                          | Exact GitLab bot/service-account username. Used to filter bot-authored events and recognize generated bot mentions. |
| `OLLAMA_BASE_URL`                | `http://localhost:11434`           | Ollama endpoint. In Compose, the default is overridden to `http://host.docker.internal:11434`.                      |
| `LLM_GATEWAY_URL`                | `https://llm-gateway.internal/v1`  | Base URL for the configured OpenAI-compatible provider.                                                             |
| `LLM_GATEWAY_API_KEY`            | _(empty)_                          | API key for that provider, if required.                                                                             |
| `JIRA_ENABLED`                   | `false`                            | Enables optional Jira lookups and MR linking.                                                                       |
| `JIRA_BASE_URL`                  | _(empty)_                          | Jira instance URL.                                                                                                  |
| `JIRA_USERNAME`                  | _(empty)_                          | Jira account username/email for API authentication.                                                                 |
| `JIRA_API_TOKEN`                 | _(empty)_                          | Jira API token.                                                                                                     |
| `JIRA_ACCEPTANCE_CRITERIA_FIELD` | `customfield_10000`                | Jira field ID used to read acceptance criteria.                                                                     |
| `JIRA_WEBHOOK_SECRET`            | _(empty)_                          | Reserved configuration; no Jira webhook endpoint is currently exposed.                                              |
| `SEMGREP_BIN`                    | `semgrep`                          | Executable path/name for Semgrep.                                                                                   |
| `GITLEAKS_BIN`                   | `gitleaks`                         | Executable path/name for Gitleaks.                                                                                  |
| `TRIVY_BIN`                      | `trivy`                            | Executable path/name for Trivy.                                                                                     |
| `OTLP_METRICS_ENABLED`           | `false`                            | Enables OpenTelemetry Protocol (OTLP) metrics export.                                                               |
| `OTLP_METRICS_URL`               | `http://localhost:4318/v1/metrics` | OTLP metrics endpoint.                                                                                              |
| `OTLP_TRACING_ENABLED`           | `true`                             | Enables OpenTelemetry trace export for atomic runs and model/tool calls.                                            |
| `OTLP_TRACING_ENDPOINT`          | `http://localhost:4317`            | OTLP gRPC endpoint for run, model, and tool traces.                                                                 |

The four `OTLP_*` variables are optional overrides: their defaults live only in
`application.yml`, so they are intentionally not listed in `.env.example`.

The scanner timeout can also be set in `application.yml` as
`willow.scanners.timeout-seconds` (default `120`); scanner binaries can be
overridden there with `willow.scanners.semgrep-bin`, `gitleaks-bin`, and
`trivy-bin`, or through the environment variables above.

### `application.yml`

Edit [`src/main/resources/application.yml`](src/main/resources/application.yml)
for non-secret application settings. Important settings include:

- `willow.fixer.*` — issue fixing plans first (a cheap model lists the files to
  change and may ask to read more of the repository), then generates one file or
  module at a time as edit blocks. `max-context-files` (default `8`; `0` turns
  off name-based lookups) files named in the issue are shown to the planner up
  front; `max-files-per-fix` (default `10`) is the largest plan Willow will
  attempt, bigger ones get a comment asking for the issue to be split and the
  `needs-split` label; `max-planning-rounds`, `max-file-requests-per-round`,
  `max-tree-paths`, `max-prompt-file-chars`, `step-attempts`,
  `planning-budget-share`, `step-max-output-tokens` and `max-related-files` (files for
  types the issue and the read files use, such as an enum, shown read-only;
  default `6`, `0` turns it off) tune the rest (see
  `application.yml`). Before publishing, the cheap planning model checks the
  result against the issue and its acceptance criteria; what is missing is
  generated and checked again, up to `max-completion-rounds` (default `2`, `0`
  turns it off) with `completion-budget-share` (default `0.3`) of the budget
  kept for it. Gaps that remain are listed under "Not complete yet" in the MR.
- `willow.budgets.default-max-tokens-per-job` and
  `willow.budgets.default-max-cost-eur-per-job` — per-run LLM budgets (defaults
  `32000` tokens and `0.25` EUR).
- `willow.budgets.default-max-duration-per-job` — maximum elapsed time for one
  run (default `5m`); the dispatcher interrupts work at the deadline.
- `willow.budgets.<use-case>.max-tokens-per-job`, `max-cost-eur-per-job` and
  `max-duration-per-job` — override those defaults for one use case, named like
  `issue-fix` or `mr-review`. Issue fixes make several model calls, so
  `application.yml` gives them `120000` tokens, `1.00` EUR and `15m`.
- `willow.observability.otlp.endpoint` — OTLP gRPC collector endpoint; also
  configurable through `OTLP_TRACING_ENDPOINT`.
- `willow.budgets.max-pipeline-fix-attempts` — maximum automatic pipeline-fix
  attempts per MR (default `2`).
- `willow.models.providers` and `willow.models.routing` — provider types,
  endpoint/API key references, model names, and EUR input/output token rates.
  The checked-in routes (including `fix-planning`, which plans issue fixes) use
  Ollama and `qwen2.5-coder:3b`; change each route's
  provider/model and rates to use a different model. Configure a route's
  `costEurPer1mIn` and `costEurPer1mOut` values in EUR per 1,000,000 tokens.
  For reasoning models on an OpenAI-compatible gateway, set `reasoningEffort`
  (`none`, `minimal`, `low`, `medium` or `high`) on the route: hidden reasoning
  uses the same output limit as the answer, so a high effort can leave no room
  for the JSON reply. If the gateway ignores that setting, give the route a
  `reasoningTokenAllowance` (extra output tokens on top of the answer limit);
  the run budget still caps the total.

Never put production credentials directly in `application.yml`. The
OpenAI-compatible provider is configured in the file but is not selected by the
default routes.

### Bot identity and generated names

`WILLOW_BOT_NAME` defaults to `Willow`. Willow normalizes the name to a
lowercase hyphenated slug for labels, branches, and comment markers. For
example, `Team Helper` produces labels such as `team-helper::ready`, branches
such as `team-helper/issue-<iid>-...`, and markers such as
`<!-- team-helper-summary -->`. Changing the name changes these identifiers;
Willow does not treat the old name's labels or markers as aliases.

Set `GITLAB_BOT_USERNAME` to the exact GitLab-generated username if users will
mention that account to request review-comment fixes. A mention of the
configured identity slug (for example `@team-helper`) is also recognized. The
username is used to ignore bot-authored webhooks.

## Repository-specific behavior

Put workflow rules in `.autumn/rules.yaml` on the repository's default branch.
Willow also reads `AGENTS.md` from that branch for issue fixes, MR reviews, and
comment fixes. Both files are cached in memory for five minutes. See
[Repository rules](docs/rules.md) for the schema, defaults, and examples.

## HTTP endpoints and operations

| Endpoint                    | Purpose                                                                                                                                                               |
| --------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `POST /api/webhooks/gitlab` | Authenticated GitLab webhook intake. Returns `202` for accepted work, `200` for ignored work, `400` for invalid payloads, and `401` for failed authentication.        |
| `GET /dashboard`            | Overview of what the service did (MRs reviewed, issues triaged, fixes), recently handled items, and KPIs; supports optional `projectId` and `weeks` query parameters. |
| `GET /dashboard/item`       | One MR, issue or pipeline (`projectId`, `type=mr\|issue\|pipeline`, `iid`): cost, every run and its steps, and a link to GitLab.                                      |
| `GET /dashboard/tasks`      | All tasks, searchable by `project` (ID or part of the path), `issue` and `mr` number.                                                                                 |
| `GET /api/metrics/summary`  | JSON metrics summary; supports optional `projectId` and `weeks` (default `4`).                                                                                        |
| `GET /actuator/health`      | Health endpoint used by the Docker health check.                                                                                                                      |
| `GET /actuator/prometheus`  | Prometheus metrics endpoint.                                                                                                                                          |

The dashboard and exposed actuator endpoints do not add application-level user
authentication. Restrict access with network policy or an authenticated reverse
proxy if they should not be public.

## Data, privacy, and cost controls

- SQLite uses WAL mode and stores webhook deduplication records, pipeline-fix
  attempt counts, run metrics, per-run step records (operation, status,
  duration, tokens and cost of each model or GitLab call), and feedback/KPI
  events. It does not store raw webhook payloads or model prompts/responses.
- Local runs use `./data/willow.db`; the container uses `/data/willow.db` on the
  `willow-data` volume. Back up this volume/file to preserve metrics.
- Each model call goes through the prompt pipeline: external GitLab text is
  isolated as untrusted content, repository guidance is bounded, and matching
  secrets/PII are redacted before calling the provider.
- Hidden characters, hidden markup, and likely prompt injection are removed
  from issue, merge request, and comment text before it is used, and counted
  as `PROMPT_INJECTION_*` guardrail events. This is pattern-based and does not
  replace human review of generated changes.
- Security scans operate on temporary directories under `WILLOW_TEMP_DIR`;
  scan workspaces are removed after the run. Secret findings are not sent to
  the model as secret values.
- Per-run token and EUR budgets stop additional model calls when exceeded.
  Configure token prices for model routes accurately if cost reporting is
  required.
- Willow creates proposal branches/MRs for fixes and never merges them
  automatically. A human remains responsible for review and merge decisions.

## Development

Run the test suite with `.\mvnw.cmd test` on Windows or `./mvnw test` on
Unix-like systems. The project uses Java 25, Spring Boot 4.2, SQLite/Flyway,
Micrometer, Thymeleaf, and JUnit/ArchUnit tests. Docker builds the production
image using the Maven wrapper's project dependencies and a Java 25 runtime.

Contributors and AI coding agents implementing or changing Willow should start
with the [technical design document](docs/willow_design.md) (`docs/willow_design.md`), which is the
detailed specification behind this README.
