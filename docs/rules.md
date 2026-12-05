# Repository triage rules

Repositories define triage behavior in `.autumn/rules.yaml` on the default branch.
The examples below show how keyword rules assign labels and priority.

| Rule | Match (case-insensitive; any keyword) | Labels added | Priority |
| --- | --- | --- | --- |
| Payments | `payment`, `checkout`, `bancontact`, or `sepa` in the issue title or description | `team::payments`, `domain::finance` | `priority::high` |
| Bug report | `NullPointerException`, `500 error`, `stacktrace`, or `crash` in the issue title or description | `type::bug` | Not set by this rule |
| Default team | Neither a matching rule nor the model supplies a `team::*` label | `team::unassigned` (configurable) | Unchanged |

Rules match when any listed keyword appears in the issue title or description.
All matching rules can contribute labels. If deterministic rules do not identify
a team, Willow asks the triage model to classify the issue; if the model also
doesn't return a team, Willow applies the configured default team label.

For example:

```yaml
version: 1
triage:
  default_team_label: "team::unassigned"
  rules:
    - name: "Payments"
      if_keywords_any: ["payment", "checkout", "bancontact", "sepa"]
      add_labels: ["team::payments", "domain::finance"]
      priority: "priority::high"
    - name: "Bug report"
      if_keywords_any: ["NullPointerException", "500 error", "stacktrace", "crash"]
      add_labels: ["type::bug"]
```

These are sample rules; teams can change keywords, labels, priority, and the
default team label to match their repository.
