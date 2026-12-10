# What has a UI in Trial Conduct

Everything a person can see and click in the app today, as of the panel navigation change
([PR 10](https://github.com/kkrumlian/trial-conduct/pull/10)). Sources: `static/index.html`, `static/a2ui-catalog.js`,
`Views.java`.

## Pages (tabs)

Each study has these tabs at the top. Pick the study in the left sidebar first.

| Tab | What it shows |
|---|---|
| **Home** | The study's findings panel, then the panels you pinned from chat. Everything reruns live each time Home opens. |
| **Chat** | Ask questions in plain English. Answers come as text, often with an interactive panel under them. Saved chats are listed per study in the sidebar. |
| **Graph** | One subject's records as a network graph (subject key box, graph controls). Reached also from "Open in graph" buttons. |
| **Files** | The ODM files the study was loaded from, exactly as received: pick a file, read it indented, step through matches, download. |
| **Settings** | Where the study came from, design gaps, and (admins) actions such as loading data or completing the design from OpenStudyBuilder (USDM), ODM metadata or by hand. |

From the account menu (bottom left):

| Page | What it shows |
|---|---|
| **Manage studies** (admins) | List of studies, **New study** (create one, optionally with demo data), delete. |
| **About** | What the app is. |
| **Sign in** | `login.html`. |

## Panels (interactive answers)

Panels are drawn by the server (A2UI) and show up in chat answers, on Home, and in the side drawer. The chat model
opens them with the `show_view` tool; buttons and rows open others.

| Panel | How to get it | What's on it | Clicks |
|---|---|---|---|
| **Study overview** | "Give me an overview of the study" | Cards: subjects, sites, protocol versions, subjects by status. Table: subjects by site. | **Findings** button (in place) |
| **Findings** | Home (always on top), "What's new since yesterday?", Findings button on the overview | Cards: Open, Open violations, New, Resolved, All (each filters the table). Table: status, severity, rule, subject, record, detail, first/last seen, resolved, days open, evidence. | Row with a subject → **drawer** |
| **Deviations** | "Show me the deviations at S01" | Cards: Deviations, Open, Important (filters). Table of deviations. | Row → **drawer**; **Prepare a visit to S01** (in place) |
| **Visits due** | "Which visits are due at S01?" | Cards: Overdue, Due now, Upcoming (filters). Table of visit windows. | Row → **drawer**; **Prepare a visit to S01** (in place) |
| **Adverse events** | "List the serious adverse events" | Cards: Adverse events, Serious, Treatment-emergent (filters). Table of AEs. | Row → **drawer** |
| **Site scorecard** | "How are the sites doing?" | Table per site: subjects, visits, out of window, missed/unreported, missing forms, queries, AEs/SAEs, deviations. | Row → that site's **Deviations** (in place) |
| **Subject timeline** | "Show me subject S01-1024's history", or any subject row | Header (status, site, arm*, dates, counts) and a timeline: consent, visits with window checks, AEs, deviations, queries, visits due. | **Open in graph**, **Adverse events**, **Deviations at S01** |
| **Draft amendment** | Admins: "What if we widen the Week 8 window to ±7 days from 15 January?" (the chat drafts it with `propose_amendment`) | The request it came from, then editable rows: new version, effective date, title, rationale, and one row per change (window, add or remove a procedure, add or remove a visit, dose for unblinded users, eligibility) with what the protocol has now. Problems are listed under the rows. | **Run what-if** (admins, about 20 s) → the amendment impact panel **in place**, with a breadcrumb back; earlier runs are links under the rows |
| **Amendment impact** | After a what-if runs, or "Show what-if 20261210125306-923" | Changes, run details (effective date, data as-of, core commit, who ran it). Cards: Would have avoided, New findings, Must re-consent, Procedures, Window moves, All (each filters the table). Table: re-consent subjects by days to next visit, new and avoided findings, procedure changes per site and visit. | Row with a subject → **drawer** (subject timeline with the draft's effects on them) |
| **Compare what-ifs** | **Compare with …** on an amendment impact panel (the study's three latest other runs), or "compare what-if X with Y" | A and B: each run's changes and effective date, and whether the data as-of date, base version and core commit match. Cards: Headline, New findings by rule, Avoided by rule, Re-consent by site, Differ, All (each filters the table). Table: each measure for A and B and B − A. | **Open A** / **Open B** → that run's impact panel **in place** |
| **Transition Watch** | **Home**, above the findings, for a study whose newest protocol version is in effect and supersedes another; or "how is the move to v2 going?" | Which version took effect when, and the share of active subjects re-consented. Cards: Not re-consented, Visits under old version, Lagging sites, Days in effect, All. Table: subjects not re-consented (by days to next visit), visits held under an older version after the effective date, each site's share re-consented. | Row with a subject → **drawer** (subject timeline) |
| **Monitoring visit prep** | "Prepare my S01 visit" or the Prepare button | Cards: visits to chase, open deviations, safety items, open queries, data quality (each picks a section). Checklist with ticks saved per user and site, "Hide done", progress bar. | Item → **drawer**; **All deviations at S01**, **Visits due at S01** (in place) |

\* Arm and dosing fields are hidden for blinded users everywhere, including exports.

### On every panel

- **Metric cards** filter the table under them; click again or the × on the "Showing" chip to clear.
- **Table**: sort by column header, filter box, rows clickable when they have a subject.
- **Toolbar**: 📌 **Pin** (saves the query to Home, not the data), **CSV** (table as shown), **PDF** (prints the panel with a report header).
- On Home, pins also have **↑ ↓** (reorder), **Refresh** and **Unpin**; the findings panel has **Refresh**.

### Navigation (new in PR 10)

- **Side drawer**: subject rows open on the right, the list stays put. Breadcrumb inside the drawer; × or Esc closes it.
- **Drill in place**: scope buttons (Findings, Prepare a visit, a site's deviations or visits due) replace the panel,
  with a breadcrumb back.
- **No duplicates**: opening something already open goes back to it and flashes it.
- Chats save only the panels an answer came with, not the clicks after.

## Outside the browser

- **MCP endpoint** (`/mcp`, OAuth): the same read-only tools for Claude and other MCP clients. No UI of its own.
- **JSON APIs** behind the UI: `/api/ui/action`, `/api/findings`, `/api/pins`, `/api/prep`, `/api/whatif`.
