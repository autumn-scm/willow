# patcher

AI-assisted development workflows on self-hosted GitLab: issue triage, issue fixing, merge request review and fixing review comments, with an isolated workspace per agent.

Model- and platform-agnostic. Work is tracked on the [Roadmap](https://github.com/orgs/autumn-scm/projects/1) board.

## Adapter configuration

GitLab requests use `GITLAB_BASE_URL` (defaults to `https://gitlab.com/api/v4`) and
`GITLAB_PRIVATE_TOKEN`. Jira is optional; set `JIRA_ENABLED=true`, `JIRA_BASE_URL`,
`JIRA_USERNAME`, and `JIRA_API_TOKEN` to enable it. Set
`JIRA_ACCEPTANCE_CRITERIA_FIELD` when the Jira instance uses a different custom field
(defaults to `customfield_10000`).

For local development, `application.yml` imports `.env` from the working directory.
Start Willow from the repository root and use unquoted `KEY=value` entries; the file
is parsed as Java properties, where quotes are otherwise part of the value.

The workflow identity is configurable with `WILLOW_BOT_NAME` (default `Willow`).
Its lowercase slug controls generated labels, branch prefixes, and comment markers;
for example, `Team Helper` uses `team-helper::ready` and
`team-helper/issue-<iid>-<timestamp>`. Renaming changes these identifiers; existing
labels, branches, and markers are not treated as aliases. Set `GITLAB_BOT_USERNAME`
to the exact GitLab-generated service-account username if comment-fix requests use
GitLab's generated mention (for example, `@project_1_bot_...`). Without it, comment
fixing still accepts a mention of the configured identity slug, such as
`@team-helper`. Configuring the username also filters webhooks authored by that bot.

Issue-fix context lookup is limited by `willow.fixer.max-context-files` in
`src/main/resources/application.yml` (default `8`). Set it to `0` to disable
retrieving referenced repository files; the issue description, acceptance criteria,
and repository guidelines are still provided.
Comment fixes are committed to a separate bot branch and proposed through a merge
request targeting the original MR's source branch; the bot no longer writes directly
to that branch.
Pipeline auto-fixes also use a proposal MR: the first fix creates a branch targeting
the failing MR's source branch, and later failed pipelines can add fixes to that same
branch up to `willow.budgets.max-pipeline-fix-attempts` in `application.yml`.

The model routes and token prices are configured in `src/main/resources/application.yml`.
`LLM_GATEWAY_URL` and `LLM_GATEWAY_API_KEY` configure the OpenAI-compatible provider;
`OLLAMA_BASE_URL` configures Ollama. Each route's token prices are configured directly in EUR.

## Run with Docker

Docker Compose builds a Java 25 image that includes Semgrep, Gitleaks, and Trivy for
security checks. Trivy uses offline dependency resolution to avoid external package
repository lookups; its vulnerability database still needs internet access to refresh.
The SQLite database and Trivy's vulnerability database cache are stored in persistent
`willow-data` and `willow-trivy-cache` volumes.

1. Copy `.env.example` to `.env` and set the GitLab credentials and webhook signing
   token. Keep `.env` private; Compose passes its values to the container.
2. Build and start Willow:

    ```powershell
    docker compose up --build -d
    ```

3. Check startup and health:

    ```powershell
    docker compose ps
    docker compose logs -f willow
    ```

Willow listens on port `8080`; configure GitLab to reach
`https://<host>/api/webhooks/gitlab` (a public HTTPS tunnel can be used for local
testing). Compose points Ollama at the Docker host on port `11434`; change
`OLLAMA_BASE_URL` in `compose.yaml` if Ollama is hosted elsewhere. Semgrep rules and
Trivy vulnerability data may need internet access when scans run.

Use `docker compose down` to stop Willow without deleting its database. To remove the
database as well, explicitly remove the `willow-data` volume.

## Repository triage and review rules

Repositories can define their workflow rules in `.autumn/rules.yaml` on the default
branch. See [docs/rules.md](docs/rules.md) for the issue triage rules and examples.

## Test issue triage with a local LLM

1. Install [Ollama](https://ollama.com/) and pull the model selected by the `triage`
   route in `src/main/resources/application.yml`:

    ```powershell
    ollama pull qwen2.5-coder:3b
    ```

2. Copy `.env.example` to `.env`. Set `GITLAB_BASE_URL` to your GitLab API root,
   `GITLAB_PRIVATE_TOKEN` to a project access token with API access, and
   `GITLAB_WEBHOOK_SIGNING_TOKEN` to a signing token generated in GitLab. Keep
   `.env` local, use unquoted `KEY=value` entries, and start Willow from the
   repository root so Spring can load it.

3. Start Willow. In a separate terminal, expose its local port `8080` over HTTPS
   with a tunnel such as ngrok:

    ```powershell
    .\mvnw.cmd spring-boot:run
    ```

    In the other terminal:

    ```powershell
    ngrok http 8080
    ```

4. In GitLab, open **Settings → Webhooks**, set the URL to
   `https://<ngrok-host>/api/webhooks/gitlab`, and enable the **Issues** trigger.
   Set the GitLab webhook **Signing token** to the same value as
   `GITLAB_WEBHOOK_SIGNING_TOKEN` in `.env`, then save the webhook.

5. Create or edit a test issue. The service receives the webhook, fetches the issue
   from the GitLab API, and runs deterministic triage rules first. If no rule
   supplies a team, it calls the configured local triage model. Check the issue
   labels, any acceptance-criteria review comment, and the application logs.
