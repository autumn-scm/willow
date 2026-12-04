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
