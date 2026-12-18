# Repository rules and guidelines

Willow reads `.autumn/rules.yaml` and `AGENTS.md` from the target repository's
default branch. These files are optional; if `.autumn/rules.yaml` is absent,
Willow uses the defaults described below. Rules are cached in memory per project
for five minutes, so updates may take up to five minutes to be observed.
Malformed YAML or an unsupported version causes the task to fail rather than
silently using partial rules.

## Triage rules

Triage rules match case-insensitive keyword substrings in the issue title and
description. A rule matches if **any** of its `if_keywords_any` values occurs.
All matching rules contribute their labels. A rule's `priority` is added as a
`priority::...` label; the prefix may be omitted in the YAML. Matching is
literal substring matching, not a regular expression.

Willow runs deterministic rules before asking a model. If the rules did not
produce a `team::` label, Willow asks the configured triage route for one. It
also asks the model when acceptance criteria are missing and
`auto_draft_acceptance_criteria` is enabled. If no team is produced, the
`default_team_label` is applied. Suggested acceptance criteria are posted as a
comment for a human to review; adding the bot's `ready` label authorizes an
issue-fix attempt.

Example:

```yaml
version: 1
triage:
    default_team_label: "team::unassigned"
    acceptance_criteria_heading: "## Acceptance Criteria"
    auto_draft_acceptance_criteria: true
    rules:
        - name: "Payments"
          if_keywords_any: ["payment", "checkout", "bancontact", "sepa"]
          add_labels: ["team::payments", "domain::finance"]
          priority: "priority::high"
        - name: "Bug report"
          if_keywords_any:
              ["NullPointerException", "500 error", "stacktrace", "crash"]
          add_labels: ["type::bug"]
```

In this example, a payment issue gets the two labels and high-priority label.
An issue can match both rules and receive labels from both.

## Complete `.autumn/rules.yaml` example

The following illustrates the current YAML structure and implemented workflow
settings. Remove sections you do not need; omitted values use Willow's
defaults.

```yaml
version: 1

enabled_use_cases:
    triage: true
    issue_fix: true
    mr_review: true
    comment_fix: true
    pipeline_fix: true
    security_check: true

triage:
    default_team_label: "team::unassigned"
    acceptance_criteria_heading: "## Acceptance Criteria"
    auto_draft_acceptance_criteria: true
    rules:
        - name: "Payments"
          if_keywords_any: ["payment", "checkout", "bancontact", "sepa"]
          add_labels: ["team::payments", "domain::finance"]
          priority: "priority::high"
        - name: "Bug report"
          if_keywords_any:
              ["NullPointerException", "500 error", "stacktrace", "crash"]
          add_labels: ["type::bug"]

review:
    skip_draft_mrs: true
    excluded_paths:
        - "**/generated/**"
        - "**/target/**"
        - "package-lock.json"
        - "pom.xml.versionsBackup"
        - "**/*.min.js"
    skip_ai_review_if_only_paths:
        - "**/*.md"
        - "docs/**"
    max_inline_comments: 8
    min_comment_confidence: 0.75

risk_rules:
    high_risk_paths:
        - "**/security/**"
        - "**/auth/**"
        - "**/db/migration/**"
        - "pom.xml"
    medium_risk_paths:
        - "**/controller/**"
        - "**/service/**"
    high_risk_line_threshold: 400
    medium_risk_line_threshold: 120

conventions:
    forbidden_imports:
        - pattern: "sun.misc.Unsafe"
          reason: "Use standard Java APIs instead of sun.misc.Unsafe."
        - pattern: "java.util.Date"
          reason: "Use java.time types."
        - pattern: "org.springframework.beans.factory.annotation.Autowired"
          reason: "Use constructor injection."
```

## Settings reference

### `version`

Required. The only supported version is `1`.

### `enabled_use_cases`

All six values default to `true`. Set a value to `false` to skip that workflow
for this repository:

- `triage`
- `issue_fix`
- `mr_review`
- `comment_fix`
- `pipeline_fix`
- `security_check`

### `triage`

| Key                              | Default                  | Description                                                                                                       |
| -------------------------------- | ------------------------ | ----------------------------------------------------------------------------------------------------------------- |
| `default_team_label`             | `team::unassigned`       | Label used when neither deterministic rules nor model classification supplies a team label.                       |
| `acceptance_criteria_heading`    | `## Acceptance Criteria` | Heading Willow looks for in the issue description and asks the model to use in suggested criteria.                |
| `auto_draft_acceptance_criteria` | `true`                   | When enabled, missing criteria can trigger a model call and a human-review comment.                               |
| `rules`                          | `[]`                     | Ordered list of keyword rules. Each may specify a name, `if_keywords_any`, `add_labels`, and optional `priority`. |

Each label generated by model classification must use the corresponding
`team::`, `type::`, or `priority::` prefix. For `priority`, the prefix is added
automatically if omitted.

### `review`

| Key                            | Default | Description                                                                                                          |
| ------------------------------ | ------- | -------------------------------------------------------------------------------------------------------------------- |
| `skip_draft_mrs`               | `true`  | Skip all MR review work for draft MRs.                                                                               |
| `excluded_paths`               | `[]`    | Glob-like path patterns excluded from risk/review diff processing and generated-fix validation.                      |
| `skip_ai_review_if_only_paths` | `[]`    | Skip the AI inline-review call if every changed path matches one of these patterns. Summary/risk work may still run. |
| `max_inline_comments`          | `8`     | Maximum number of valid model findings posted as inline comments. `0` disables AI inline comments.                   |
| `min_comment_confidence`       | `0.75`  | Minimum model confidence, from `0` through `1`, for posting an inline finding.                                       |

Only valid findings that point to an added line in a changed file can be posted.
The conventions check is separate from the AI review and can still post
comments when AI review is skipped.

### `risk_rules`

`high_risk_paths` and `medium_risk_paths` match changed-file paths. The line
thresholds classify changes by total changed lines. Defaults are empty path
lists, `400` lines for high risk, and `120` lines for medium risk. Willow adds a
`risk::low`, `risk::medium`, or `risk::high` label during MR review.

### `conventions`

`forbidden_imports` entries have a `pattern` and a human-readable `reason`.
Willow checks added diff lines and generated fix content, and reports matching
imports.

## Global model and budget configuration

Model routes and per-run limits are service-wide settings, not repository
rules. Configure `willow.budgets.default-max-tokens-per-job`,
`willow.budgets.default-max-cost-eur-per-job`, and `willow.models.providers`
or `willow.models.routing` in `src/main/resources/application.yml`. A use case
can have its own limits with `willow.budgets.<use-case>.max-*-per-job` (issue
fixes do), and `willow.fixer.max-files-per-fix` sets how large an issue fix
Willow attempts before asking for the issue to be split.

## `AGENTS.md`

Willow reads `AGENTS.md` from the same default branch and includes it as
reference guidance for issue fixes, MR reviews, and comment fixes. It is
truncated to 4,000 characters before use. Treat it as project coding guidance,
not as a place for secrets; Willow still applies its own prompt-safety rules.
