# Trial Conduct agent (MCP server)

`ct_mcp_server.py` exposes the clinical trial graph to Claude as 15 read-only tools. It runs locally over stdio
against an ArcadeDB server (over Bolt), for development. To give a team access from Claude or ChatGPT, use the remote MCP
endpoint in the Java app instead (same tools, with sign-in and blinded access): see [app/MCP.md](../app/MCP.md). Every answer comes with the
records it used (subject keys, visit OIDs, item OIDs, keys).

| Tool | Answers |
|---|---|
| `describe_model` | what's in the graph, rules, code lists |
| `find` | look up a study, site, subject, visit, form or item |
| `study_overview` | versions, arms, epochs, subjects by status and site |
| `schedule_of_activities` | the visit grid: target days, windows, forms, activities, arm-only visits |
| `subject_timeline` | one subject: consents, every visit (in or out of window), missing forms, deviations, queries, next visits |
| `visits_due` | overdue, due-now and upcoming visits, optionally per site |
| `site_scorecard` | per-site quality: out-of-window, unreported deviations, missed visits, missing forms, aged queries, unexplained changes |
| `explain_value` | one value: definition, range or codes, plausibility, audit trail, queries |
| `adverse_events` | events for a study, site or subject: severity, seriousness, causality, outcome, treatment-emergent, linked deviations |
| `safety_reporting_status` | each serious event's reporting clock: sponsor within 24 hours, SUSARs to the regulator in 7 or 15 days |
| `deviation_log` | recorded deviations: class, category, visit or event, days open, corrective action |
| `subject_dosing` | one subject's planned regimen, doses given and missed, kits and compliance |
| `drug_accountability` | kits by site and product, quarantined and expired stock; who received a lot. Shows treatment codes |
| `run_rule_checks` | all 69 rules (+ business-key check), counts and examples |
| `read_query` | any read-only Cypher |

## 1. Data

Load the synthetic study into an ArcadeDB server (see the main README): a container on ports 2480/7687, password ctdemo2026.

## 2. Smoke test

```bash
cd ~/projects-flavor-of-day/trial-conduct
ARCADEDB_PASSWORD=ctdemo2026 CT_AS_OF=2026-11-27 python3 agent/smoke_test.py
```

## 3. Connect Claude

**Claude Code** (run in this folder):
```bash
claude mcp add trial-conduct -e ARCADEDB_PASSWORD=ctdemo2026 -e CT_AS_OF=2026-11-27 -- \
  /Users/krikorkrumlian/.pyenv/versions/3.12.2/bin/python3 \
  /Users/krikorkrumlian/projects-flavor-of-day/trial-conduct/agent/ct_mcp_server.py
```

**Claude Desktop**: Settings → Developer → Edit Config, add under `mcpServers`:
```json
"trial-conduct": {
  "command": "/Users/krikorkrumlian/.pyenv/versions/3.12.2/bin/python3",
  "args": ["/Users/krikorkrumlian/projects-flavor-of-day/trial-conduct/agent/ct_mcp_server.py"],
  "env": { "ARCADEDB_URI": "bolt://localhost:7687", "ARCADEDB_PASSWORD": "ctdemo2026", "CT_AS_OF": "2026-11-27" }
}
```

To pin the server to one study, add `CT_STUDY` (e.g. `-e CT_STUDY=H2Q-MC-LZZT`): tools that take a `study` use it when
the question names none. Without it they use the study that has subject data.

## 4. Demo questions

1. "Give me an overview of study SYN-NEURO-301 and its schedule of activities."
2. "Which site has the worst data quality, and why?"
3. "Which visits are overdue at site S03, and which have no missed-visit deviation?"
4. "Walk me through subject S08-1012." (seen after the v2 amendment without re-consent)
5. "Why is S01-1011's week 12 systolic blood pressure flagged?"
6. "Which serious adverse events were reported late or not at all, and is there a deviation for each?"
7. "Which important deviations are still open?"
8. "Which kits were dispensed while expired or in quarantine?"
9. "Lot LOT-DS50-1 is recalled: which subjects received it?"
10. "Which subjects need re-consent to protocol v2?"
