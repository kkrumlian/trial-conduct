# Changelog

## Unreleased
- **Faster rule checks.** Core rewrites the three slowest rule queries (`duplicate-visit-occurrence`,
  `compliance-out-of-range`, `compliance-no-deviation`) with the same results; a full rule pass drops from about 5 s to
  1 s on 2 CPUs, which speeds up Amendment What-If, the findings refresh at startup and each day, and `run_rule_checks`.
- **Licences.** The application is under the Business Source License 1.1 (production use on your own trials allowed;
  no hosted service or resale; converts to Apache 2.0 on 2030-12-08). Trial Conduct Core is under Apache 2.0. Added
  THIRD-PARTY-NOTICES.md and CONTRIBUTING.md (DCO sign-off); the core submodule URL is now HTTPS.
- **Compare what-ifs and Transition Watch.** An impact panel can be compared with the study's other recent runs, measure
  by measure (`whatif_compare`), with a warning when the runs aren't like for like. Home shows **Transition Watch** once a
  newer protocol version is in effect: subjects not yet re-consented, visits held under an older version after the
  effective date, and sites lagging the study's re-consent share (`transition_watch`).
- **Drafting an amendment from chat.** Admins can say what they want to change ("widen the Week 8 window to ±7 days
  from 15 January"); the chat's `propose_amendment` tool turns it into a draft delta, checks it against the current
  protocol and shows it as an editable panel (`amendment_draft`). It never runs anything: **Run what-if** on the panel
  runs the edited draft and opens the impact panel. Drafts are saved with the request they came from and their runs.
- **Amendment impact panel.** Each what-if is saved (delta, as-of date, core commit, who ran it, results) and drawn as
  a panel: would have avoided, new findings, re-consent by days to next visit, procedures per site, window moves; a
  subject row opens the draft's effect on them in the drawer. `GET /api/whatif` lists a study's runs.
- **Amendment What-If (sandbox).** `POST /api/whatif` runs a draft protocol amendment (a design delta: windows,
  activities, visits, dose, eligibility, effective date) against a study's own data in a scratch database: the rules
  run before and after, with visits from the effective date bound to the new version (forward) and with the window
  changes applied to past visits (hindsight), plus re-consent and workload projections. The live graph and findings
  are never written to. `WHATIF_ENABLED=false` turns it off. See [app/README.md](app/README.md#amendment-what-if).
- **Panel navigation.** Clicking in a panel no longer stacks new panels under it. Subject rows open in a side drawer
  with a breadcrumb (× or Esc closes it); scope buttons such as a site's deviations or visit prep replace the panel in
  place with a breadcrumb back; opening something already open goes back to it. Chats save the answer's panels only,
  not every drill-down. See [app/README.md](app/README.md#answers-as-panels-a2ui).
- **Findings.** Rule results are now kept as findings (one per rule and record, linked to the record and the evidence
  the rule matched) with a status and a history: opened, last seen, resolved, reopened. The rules run at startup, after
  each load, every day at 00:05 and on demand, and each run compares its results with the stored findings. Each
  study's Home tab opens with a findings panel (open, open violations, new, resolved). Rules in core now return their
  evidence keys. See [app/README.md](app/README.md#findings).
- **Live dates.** Live studies are evaluated as of today (`CT_TIMEZONE`); only the demo studies keep the fixed date
  `CT_AS_OF`. `run_rule_checks` takes a `study`.
- **Workflow on panels.** Four additions to the A2UI panels. *Drill-down*: a metric card filters the table under it.
  *Export*: CSV (the table as shown) and PDF (the panel printed alone, with a report header) on every panel, built
  from what the server gave this user, so blinded exports carry no treatment data. *Home*: pin a panel to the study's
  new Home tab; the pin keeps the query, not the data, and runs again as the viewer each time Home opens; pins can be
  reordered and removed. *Monitoring visit prep*: "Prepare my S01 visit" builds a checklist for the site (visits
  overdue or due, open deviations, AEs and late SAE reports, open queries, data quality gaps) whose ticks are saved
  per user, study and site. See [app/README.md](app/README.md#answers-as-panels-a2ui).
- **Answers as panels (A2UI pilot).** Chat answers about deviations, visits due, adverse events, sites, a study's
  overview or one subject's history now come with an interactive panel under the text: metric cards, a sortable,
  filterable table, or the subject's timeline (visits with window checks, AEs, deviations, queries, visits due).
  Clicking a row or button opens the subject, a site's deviations or its visits due as another panel. Panels are
  [A2UI](https://a2ui.org) v1.0 messages built on the server from the same read-only tools, run as the signed-in user,
  so blinded users never get arm or dosing data in them. They are saved with the chat and redrawn when it's opened.
  `A2UI_ENABLED=false` turns them off. See [app/README.md](app/README.md#answers-as-panels-a2ui).
- **Studies as projects.** A left sidebar replaces the header: New chat, the studies (Demo ones labelled) with
  + New study for admins, and under the selected study its saved chats. Chats are kept on the server per user, study
  and tenant (`/api/chats`), with the lookups behind each answer, and can be renamed and deleted; a chat made with
  unblinded access stays hidden from a user who is blinded now. Each study has Chat, Graph, Files and Settings tabs.
  Chats kept only in the browser before this aren't carried over.
- **App header.** The app is called Trial Conduct, with its logo in the header and on the sign-in page; the as-of date
  and model name are gone from the header. The ODM files tab is gone too: each study's files now open from its
  **Files** button on the Studies tab (`/#studies/<study>/files`; old `#odm` links go there).
- **Demo study.** A fresh install (and, hosted, each new tenant) opens with the built-in bundle's studies loaded and
  labelled Demo: SYN-NEURO-301 (synthetic) and the LZZT pilot design. Admins can hide any study (kept, but left out of
  the selector and the assistant's study list) or delete it, which rebuilds the tenant's database from the other
  studies' bundles; deleting the demo removes both demo studies and it stays gone until `LOAD_ON_START=always`. The
  demo's ODM files leave the ODM files tab with it. See [app/README.md](app/README.md#demo-study).
- **New study.** Admins add a study from the new Studies tab: from a USDM file, an OpenStudyBuilder study id, ODM
  files from the EDC, or typed in by hand. The app runs the core's Python importers as a subprocess
  (`app/importer/import_study.py`), shows a report, and offers a gaps screen to pick the day-0 visit and add visit
  windows, arms and epochs (ODM 1.3 has none of these; ODM 2.0 has all but day 0). Loading adds the study next to the
  tenant's others without wiping them; changing a loaded study's design rebuilds the tenant's database from its
  studies' bundles. Uploaded ODM files show in the ODM files tab. The Docker image now includes Python 3 with rdflib
  and pyyaml, the core and the importer. See [app/README.md](app/README.md#new-study).
- **Tenants.** Every study, user, upload and setting now belongs to a tenant, and each tenant has its own graph
  database (`DATA_DIR/tenants/<id>/graph` embedded, or `ARCADEDB_DATABASE_<id>` on a server, created when missing).
  Self-hosted installs run one tenant, `default`, whose database stays in `DATA_DIR/graph`, so nothing changes for them;
  hosted installs list more in `TENANTS` and put users in one with `tenant:username` in `APP_USERS_FILE`. The chat,
  Graph tab, studies list, `/api/health` and `/mcp` answer from the signed-in person's tenant. Each tenant records its
  studies and the bundle each came from in `studies.json`, so its database can be rebuilt. New role `admin`
  (unblinded, may manage the tenant's studies); `APP_USER` is now an admin by default (`APP_USER_ROLE=admin`).
  See [app/README.md](app/README.md#tenants).
- **The app can use an ArcadeDB server instead of its embedded database.** `GRAPH_MODE=remote` connects over Bolt
  with the same `ARCADEDB_URI`, `ARCADEDB_USER`, `ARCADEDB_PASSWORD` and `ARCADEDB_DATABASE` settings as
  `core/graphdb.py`; `GRAPH_MODE=embedded` (the default) is unchanged. `LOAD_ON_START=auto` fills an empty remote
  database from the bundle and leaves one with data alone; `LOAD_ON_START=always` wipes a remote database only with
  `ARCADEDB_ALLOW_WIPE=true`. The 15 tools and the Graph tab return identical results in both modes on the same
  bundle. New dependency: the Neo4j Java driver 6.4 (Apache 2.0), used only as the Bolt client. See
  [app/README.md](app/README.md#embedded-or-remote-database).
- **Removed `agent/`, the Python stdio MCP server.** The Java app's built-in `trial-conduct-mcp` server at `/mcp`
  replaces it. Gone with it: `agent/smoke_test.py` and `agent/remote_mcp_test.py` (the end-to-end test of `/mcp`
  with the official MCP Python client); `app/MCP.md` now points to `curl` and MCP Inspector for checks.
- **The remote MCP server is now called `trial-conduct-mcp`** (its `serverInfo` name, the docs and
  `agent/remote_mcp_test.py`). Clients that check the name need updating.
- **Fixed: the OAuth sign-in page did nothing after "Sign in and allow" or "Cancel" in Chrome.** Its CSP had
  `form-action 'self'`, which Chrome also applies to the redirect back to the client, so the 302 to the client's
  callback was blocked. The page now also allows the registered redirect URI's origin.
- **Split into separate git repositories.** `trial-conduct-core` holds the model (ontology, rules, Cypher, importers,
  synthetic data, validation); `trial-conduct` holds the Java app, the Python MCP server and the
  deploy files, and mounts the core as a git submodule at `core/`. The Maven build and the Dockerfile read the rule
  checks from `core/cypher/`, the stdio MCP server finds `graphdb.py` and the checks in `core/`, and
  `loaders/export_bundle.py` writes the bundle to the sibling `app/` folder (or `CT_APP_DIR`).
- **Neo4j replaced by ArcadeDB (Apache 2.0)**, so the app can be shipped closed source. The Java app embeds ArcadeDB
  26.11.1 (native openCypher engine) instead of Neo4j Community 5.26 (GPLv3); the Python tools (loaders, `synth/verify.py`,
  `rules/run_parity.py`, the stdio MCP server) talk to an ArcadeDB server over Bolt, still through the `neo4j` Python
  package, which is only the Bolt client (Apache 2.0). All 69 rules plus the business-key check return identical rows
  on Neo4j and ArcadeDB for the synthetic and LZZT studies; none needed rewriting. The 15 tools (blinded and unblinded)
  and the Graph tab return the same results.
  - Renamed: `neo4j/` → `cypher/`, `neo4j/owl_to_ogs.py` → `cypher/owl_to_cypher.py`, `loaders/neo4j_writer.py` →
    `loaders/graph_writer.py`, `load_dataset.py --neo4j` → `--db`. New `graphdb.py` holds the connection settings:
    `ARCADEDB_URI` (default `bolt://localhost:7687`), `ARCADEDB_USER` (`root`), `ARCADEDB_PASSWORD`, `ARCADEDB_DATABASE`
    (`trialconduct`) replace `NEO4J_URI`/`NEO4J_USER`/`NEO4J_PASSWORD`.
  - Nodes get all their labels in the `MERGE` that creates them (`MERGE (n:Reference:VisitType {uri: ...})`), not with a
    later `SET n:Label`, which ArcadeDB can't do on a node that has a unique index. The data bundle was rewritten the same
    way (same rows).
  - Queries without a full `ORDER BY` now have one (epochs, forms and activities per visit, visits on the same day,
    `find`, rule examples), so results come back in the same order on any database.
  - The app's database moves to `DATA_DIR/graph` (default `./data`, `/data` in Docker); `NEO4J_PAGECACHE` and the
    `BOLT_*` settings are gone (the embedded database has no network port; browse a copy in ArcadeDB Studio instead).
    An existing Docker volume still holds the old Neo4j files: `docker compose down -v` removes them.
  - Dropped the Neo4j-only outputs: the Ontology Graph Spec files (`open-ct.ogs.*`, now `cypher/graph-model.*` with
    the same content), the Spec's JSON schema and the Neo4j Browser style.
- Removed `app-node/`, the earlier Node.js chat app. The Java app in `app/` replaces it; the Python MCP server in
  `agent/` stays (Java/Python parity tests and `agent/remote_mcp_test.py` use it).
- Remote MCP server in the Java app: `/mcp` speaks MCP Streamable HTTP (stateless, JSON responses) with the same 15
  tools, so Trial Conduct can be added as a custom connector in Claude and ChatGPT. Sign-in by OAuth 2.1 (discovery,
  dynamic client registration, PKCE, refresh tokens; the app's own users) or static bearer tokens (`MCP_TOKEN`,
  `MCP_TOKEN_UNBLINDED`). Users are blinded or unblinded (`APP_USER_ROLE`, `APP_USERS_FILE`): blinded access hides
  `subject_dosing`, `drug_accountability` and `read_query` and removes arm assignment from results, the chat and the
  Graph tab. `CT_STUDY` (or `?study=` on the connector URL) sets the default study. `OPENAI_API_KEY` is now optional:
  without it the chat page is off and the rest still works. Guide in `app/MCP.md`; end-to-end test with the official MCP
  client in `agent/remote_mcp_test.py`.
- Study selector in the Java chat app: a list at the top with every loaded study (SYN-NEURO-301, H2Q-MC-LZZT) and
  "All studies". It scopes the chat (tools that take a `study` get the selected one unless the question names another),
  the Graph tab (subject list and lookup) and the ODM files tab. The choice is kept in the URL (`?study=`) and the browser.
  New endpoints `/api/studies` and `/api/subjects?study=`; `/api/graph` takes `study`. The MCP server takes an optional
  `CT_STUDY` default.
- Renamed the product from Open CT (Open Clinical Trials Ontology) to **Trial Conduct** (trialconduct.com): README and
  docs, ontology titles, the Java chat app ("Trial Conduct Chat"), the MCP server (now registered as
  `trial-conduct`), the Docker image, compose service and container folder (`trial-conduct-chat`). Unchanged on purpose:
  the `https://w3id.org/open-ct/ontology#` namespace, `org.openct` Java package, `open-ct-chat.jar`, bundle format
  `open-ct-bundle/1`, `open-ct.ogs.*` file names, `OPEN_CT_FORMATS`, the `open_ct.formats` entry point, the pseudonym
  salt and the browser's saved-chat key.
- Dosing module (`ct-dosing.ttl`): products, dosing regimens per arm and protocol version, doses given and missed, kits and
  accountability records; deviations can name a dose or kit. Compliance is computed, not stored. 25 rules, 30 failing and 2 valid
  fixtures, 6 competency questions (GAP02 closed).
- Importer plugins `irt` and `fhir-med`; `sdtm` also reads EX, EC and DA; `validation/test_dosing.py`.
- Synthetic study: 919 doses, 974 kits, 2,701 kit movements, 24 more planted problem types. Earlier plants unchanged.
- Tools `subject_dosing` and `drug_accountability` in the MCP server and the Java app.
- Safety module (`ct-safety.ttl`): adverse events and safety reports, aligned with SDTM AE and the FHIR R5 Adverse Event
  Clinical Research IG. Treatment-emergent, SUSAR and 'late' are computed, not stored.
- Deviations strengthened: class (important or not), occurred and resolved dates, corrective action, a link to the adverse
  event concerned, and two new categories (safety reporting, other). `deviations.csv` takes the new columns, all optional.
- 22 new rules (16 safety, 6 deviation), 30 failing and 3 valid fixtures, 6 competency questions (GAP01 closed).
- Importer plugins `sdtm` (AE, DV; Dataset-JSON or CSV), `fhir-ae`, `odm-ae` (CDASH forms), `safety` (safety database CSVs);
  `validation/test_safety.py`. FHIR auto-detection now tells AdverseEvent files from schedules.
- Synthetic study: 302 adverse events (44 serious), 60 safety reports, 48 deviations, 22 more planted problem types.
  Everything planted before is unchanged.
- Tools `adverse_events`, `safety_reporting_status` and `deviation_log` in the MCP server and the Java app; the subject
  timeline and site scorecard include safety; the app's graph view shows events, reports and late-reporting findings.
- Pluggable formats (`loaders/formats/`): every importer and exporter is an adapter with one interface, found by
  name through a registry (built-ins, `OPEN_CT_FORMATS`, or the `open_ct.formats` entry point). `load_dataset.py`
  takes `--in FORMAT=PATH` (with `auto` detection), `--export FORMAT=OUT` and `--list-formats`; old flags still work.
- CDISC USDM 4 importer (`loaders/usdm.py`, also reads 3.x): study, versions, sponsor, phase, indications, arms,
  epochs, objectives, eligibility criteria, encounters, anchor and timing windows, activities and the schedule.
  Tested on CDISC's own LZZT pilot example (`fixtures/usdm/`); all design rules pass on it.
- USDM 4 exporter (`loaders/usdm_export.py`): validates against CDISC's USDM 4.0.0 API schema; round trips are lossless.
- OpenStudyBuilder adapter (`--in osb=<study id or file>`): pulls a study through OpenStudyBuilder's DDF (USDM) API.
  Not yet tried against a live server. Concept alignment in `validation/osb-alignment.md`.
- App bundle now also holds the CDISC LZZT protocol loaded from USDM (`export_bundle.py --usdm …`). Tools pick the
  study with subjects when none is named, and match part of a study ID (e.g. "LZZT"), in both the Java app and the MCP server.
- `validation/test_usdm.py` (21 checks) added to `run_all.py`; coverage table in `validation/usdm-coverage.md`.
- `app/`: Java chat app (OpenAI function calling) with embedded Neo4j 5.26 and the study data loaded on first start
  from a bundle (`loaders/export_bundle.py`). Its 10 tools return the same output as the Python MCP tools on the same
  data; planted-truth verification passes against the embedded database. Docker image and compose file for remote deploy.
- `loaders/neo4j_writer.py`: load plan separated from execution so the same statements feed the Java bundle.

## 0.1.0 (2026-11-27)

First version.
- Design module (`ct.ttl`) and conduct module (`ct-conduct.ttl`), reference lists, structural shapes, disjointness.
- 22 business rules (6 design, 16 conduct) defined once in `rules/rules.yaml`, compiled to SHACL-SPARQL and Cypher.
- Validation: HermiT consistency, quality budgets with ratchets, 29 rule fixtures, 17 competency questions,
  SHACL/Cypher parity test.
- Neo4j: Ontology Graph Spec translation, schema, reference import, checks, Browser style.
- Loaders: HL7 FHIR Vulcan SoA IG (tested on the IG's H2Q-MC-LZZT example), CDISC ODM 1.3.2 and 2.0 metadata and
  clinical data with audit trail, CTMS/IRT CSVs; batched Neo4j writer.
- Synthetic study SYN-NEURO-301 with 16 planted problem types and a verifier (all match).
- MCP server with 10 read-only tools.
