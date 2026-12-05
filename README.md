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

The model routes and token prices are configured in `src/main/resources/application.yml`.
`LLM_GATEWAY_URL` and `LLM_GATEWAY_API_KEY` configure the OpenAI-compatible provider;
`OLLAMA_BASE_URL` configures Ollama. Each route's token prices are configured directly in EUR.

## Repository triage and review rules

Repositories can define their Willow rules in `.autumn/rules.yaml` on the default
branch. See [docs/rules.md](docs/rules.md) for the issue triage rules and examples.

## Test issue triage with a local LLM

1. Install [Ollama](https://ollama.com/) and pull the model selected by the `triage`
   route in `src/main/resources/application.yml` (currently `qwen2.5-coder:3b`):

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

5. Create or edit a test issue. Willow receives the webhook, fetches the issue
   from the GitLab API, and runs deterministic triage rules first. If no rule
   supplies a team, it calls the configured local triage model. Check the issue
   labels, any acceptance-criteria review comment, and Willow's console logs.
