# Trial Conduct Chat (Java)

A chat interface to the clinical trials graph that uses the OpenAI API, and a remote MCP server for Claude, ChatGPT
and other MCP clients. One Java process holds everything:

- **Embedded ArcadeDB 26.11** (Apache 2.0) runs inside the app (no separate database) and answers openCypher with
  its native Cypher engine. The database lives in `DATA_DIR/graph`. Set `GRAPH_MODE=remote` to use an ArcadeDB
  server instead (see [Embedded or remote database](#embedded-or-remote-database)).
- **Study data loads on first start** from a bundle inside the jar (`src/main/resources/bundle/ct-graph.json.gz`).
  An empty database is filled automatically (about 5 s); later starts skip the load.
- **15 read-only tools** (`Tools.java`), ported from the earlier Python MCP server with the same Cypher and checked to
  return identical output on the same data. Tool queries run in transactions that are always rolled back.
- **OpenAI function calling** (Chat Completions): the model picks tools, the app runs them and streams each step to the page.
- **Studies as projects.** A sidebar on the left lists the studies (and "All studies"); each study holds its own chats,
  like projects in ChatGPT or Claude. Chats are saved on the server per user, per study and per tenant
  (`DATA_DIR/chats/<user>/` in the default tenant, `DATA_DIR/tenants/<tenant>/chats/<user>/` in others), with the
  lookups behind each answer, and can be renamed or deleted. A chat made with unblinded access is never shown to the
  same user once they're blinded. **New chat** and **+ New study** sit at the top of the sidebar; your account
  menu (Manage studies for admins, About, Sign out) at the bottom, and a status dot next to the logo. On a phone the sidebar opens from the ☰ button.
- **Chat page** with the lookups behind every answer, protected by a login when `APP_PASSWORD` is set.
- **Graph tab**: one subject's records as a graph (rings = hops from the subject) and each rule finding replayed
  hop by hop along the relationships that prove it. Answers in the chat that look at a subject link straight to it
  (`/#graph/S08-1003`). Drawn with Cytoscape.js (MIT).
- **Inside a study**: tabs for **Chat**, **Graph**, **Files** and **Settings**. Files are the files the study was
  loaded from (the CDISC ODM files, built in or uploaded), exactly as received, with a summary of each, an indented
  and coloured XML view, search within a file or across the study's files, and download
  (`/?study=SYN-NEURO-301#files`). Settings shows where the study came from and, for admins, Design gaps, Hide and
  Delete.
- **Remote MCP server** at `/mcp` (Streamable HTTP) with OAuth sign-in or bearer tokens, so people can add Trial
  Conduct as a custom connector in Claude or ChatGPT. See **[MCP.md](MCP.md)** for setup and how to connect.
- **Blinded and unblinded users.** Blinded users don't get the dosing, drug accountability and Cypher tools, and arm
  assignment is hidden everywhere else (chat, MCP and the Graph tab). See [MCP.md](MCP.md#blinded-and-unblinded-access).
- **The selected study** scopes the chat (tools that take a `study` get it unless the question names another study),
  the Graph tab's subjects and the Files tab. It is kept in the URL (`/?study=H2Q-MC-LZZT`, `?study=all`) and in the
  browser; a saved chat opens at `#chat/<id>`.

## Deploy on a remote machine (Docker)

```bash
# copy the whole trial-conduct folder to the machine, then:
cd trial-conduct/app
cp .env.example .env        # set APP_PASSWORD, and OPENAI_API_KEY if you want the chat page
docker compose up -d --build
docker compose logs -f      # wait for "ready: 260 subjects"
```
Open `http://<server>:3000` and log in as `admin` with your `APP_PASSWORD`. For internet access put HTTPS in front
(e.g. Caddy: `your.domain { reverse_proxy localhost:3000 }`) and don't expose port 3000 directly. The machine needs
about 2 GB of RAM free.

## Public demo on Google Cloud Run

A scale-to-zero demo with a "Warming up" page during cold starts, a one-click demo user and daily chat caps:
[cloudrun/README.md](cloudrun/README.md).

## Run without Docker (Java 21 + Maven)

```bash
cd app && mvn -q package -DskipTests
OPENAI_API_KEY=sk-... APP_PASSWORD=change-me java -jar target/open-ct-chat.jar     # needs target/lib next to the jar
```

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `OPENAI_API_KEY` | (none) | your key; without it the chat page is off and the rest (Graph, ODM files, `/mcp`) still works |
| `OPENAI_MODEL` | `gpt-6.2-sol` | any model with function calling on your account |
| `OPENAI_API` | `responses` | `responses` calls `/v1/responses` (newer models need it for function tools); `chat` calls `/v1/chat/completions`, for gateways that only offer that |
| `OPENAI_REASONING_EFFORT` | `low` | `low`, `medium`, `high` for reasoning models; ignored for gpt-4.x; blank leaves it out |
| `OPENAI_BASE_URL` | `https://api.openai.com/v1` | for Azure OpenAI or a gateway that speaks the same API |
| `APP_USER` / `APP_PASSWORD` | `admin` / (none) | browser login (in the default tenant); set a password before exposing the app |
| `APP_USER_ROLE` | `admin` | that user's access: `admin` (unblinded, and may add, hide and delete studies), `unblinded` or `blinded` |
| `APP_USERS_FILE` | (none) | more users, one per line: `username role password`; write `tenant:username` to put a user in another tenant |
| `TENANTS` | (none) | hosted installs: more tenants besides `default`, comma separated, each `id` or `id:Display name` (see [Tenants](#tenants)) |
| `TENANT_NAME` | `Default` | the default tenant's display name |
| `MCP_*`, `PUBLIC_URL`, `CT_STUDY` | | the MCP endpoint, its sign-in and default study: see [MCP.md](MCP.md#settings) |
| `CT_AS_OF` | `2026-11-27` | the date demo studies are evaluated as of (the synthetic data's "today"); live studies always use today (see [Findings](#findings)) |
| `CT_TIMEZONE` | the server's zone | the time zone of "today" for live studies and of the daily findings run (00:05), e.g. `America/New_York` |
| `CT_TODAY` | (none) | tests only: pretend today is this date for live studies |
| `DATA_DIR` | `./data` (`/data` in Docker) | the embedded database (`graph/`), the OAuth signing key and, if you put it there, the users file |
| `GRAPH_MODE` | `embedded` | `embedded`: ArcadeDB inside the app, in `DATA_DIR/graph`; `remote`: an ArcadeDB server over Bolt (below) |
| `ARCADEDB_URI` | `bolt://localhost:7687` | remote mode: the server's Bolt address (host and port) |
| `ARCADEDB_USER` / `ARCADEDB_PASSWORD` | `root` / (none) | remote mode: the server login; the password is required |
| `ARCADEDB_DATABASE` | `trialconduct` | remote mode: the default tenant's database on that server; other tenants use `ARCADEDB_DATABASE_<tenant>` |
| `ARCADEDB_HTTP_URL` | `http://<Bolt host>:2480` | remote mode: ArcadeDB's HTTP API, used only to create a new tenant's database |
| `LOAD_ON_START` | `auto` | `auto` loads the startup bundle into a new tenant's empty database, `always` wipes each tenant's database and reloads the startup bundle and the studies added in the app, `never` skips |
| `ARCADEDB_ALLOW_WIPE` | `false` | remote mode: must be `true` as well before `LOAD_ON_START=always` may wipe the remote database |
| `BUNDLE` | (bundle in the jar) | path to a different `.json.gz` bundle |
| `MAX_TOOL_ROUNDS`, `MAX_TOOL_CHARS` | `8`, `60000` | limits per question |
| `WHATIF_ENABLED` | `true` | Amendment What-If: simulate a draft protocol amendment on a study's data in a sandbox (see [Amendment What-If](#amendment-what-if)) |
| `CT_CORE_COMMIT` | git in the core | the core commit saved with each what-if (set it in images, which have no git) |
| `A2UI_ENABLED` | `true` | chat answers can include interactive panels (see [Answers as panels](#answers-as-panels-a2ui)) |
| `SOURCES_DIR` | (copies in the jar) | a folder of ODM files + `manifest.json` to show as the studies' files instead |
| `CT_PYTHON`, `CT_CORE_DIR`, `CT_IMPORTER` | `python3`, `../core`, `importer/import_study.py` | how New study runs the Python importers (see [New study](#new-study)); `OSB_API_URL` / `OSB_TOKEN` for OpenStudyBuilder |
| `DEMO_BUNDLE` | `true` with the built-in bundle, else `false` | whether the startup bundle's studies are labelled Demo |
| `ENABLE_TOOL_ENDPOINT` | `false` | `POST /api/tool-test` runs one tool without the model (testing only; respects the caller's blinding) |

## Answers as panels (A2UI)

Besides Markdown, a chat answer can carry interactive panels: metric cards, sortable and filterable tables, and a
subject's timeline, with buttons and clickable rows that drill in (a subject, a site's deviations, a site's visits due).
They use [A2UI](https://a2ui.org) v1.0, an open standard (Apache 2.0) where the server sends a declarative description
of the UI and the page draws it with its own registered components.

- The model gets one more tool in the chat, `show_view`, with a view name (`subject_timeline`, `deviations`,
  `site_scorecard`, `visits_due`, `adverse_events`, `study_overview`, `visit_prep`) and the usual arguments. It never writes UI or
  data: `Views.java` runs the matching read-only tool as the signed-in user, through the same blinding as every other
  call (and strips arm and dosing fields again for blinded users), and builds the A2UI messages from that result.
  The model gets the same data back, so it doesn't call the tool twice. `/mcp` is unchanged.
- The page receives each panel as an `a2ui` server-sent event and renders it with the vendored A2UI Lit renderer and
  the Trial Conduct catalog in `static/a2ui-catalog.js` (MetricCard, DataTable, SubjectTimeline, Checklist) next to the A2UI basic
  catalog (Column, Row, Text, Button). Anything else is rejected by the renderer's schema validation.
- A button or row sends its action to `POST /api/ui/action`, which accepts only a fixed list of actions and runs the
  view as the signed-in user. The panels an answer came with are saved with it in the chat and drawn again when the
  chat is opened; what was opened from them is not.
- **Navigation.** A click never adds a panel below the one clicked. A row with a subject (and the subject panel's
  own buttons) opens in a side drawer on the right, which keeps a breadcrumb and closes with × or Esc; the list stays
  where it was. A button that changes the scope (a site's deviations, visits due, visit prep, findings) replaces the
  panel in place, with a breadcrumb back to where it came from. Opening something that is already open (the subject
  in the drawer, or a panel earlier in the breadcrumb) goes back to it instead of opening it twice. The same applies
  to the panels on Home.
- **Drill-down.** A metric card above a table filters it to the rows it counts (Open, Important, Overdue, Serious and
  so on); click it again, or the × on the "Showing" chip, to see every row. On a visit prep checklist the cards pick a
  section.
- **Export.** Each panel has CSV and PDF buttons. CSV holds the table as shown (drill-down, filter and sort applied,
  every row); PDF prints the panel alone with a report header (study, as-of date, who printed it, and "Blinded view"
  for blinded users), so the browser's print dialog saves it as PDF. Both work from the panel the server built for
  this user, so a blinded export never has arm or dosing data; arm and dose columns are also dropped for blinded users.
- **Home (pinned panels).** 📌 Pin on a panel saves its query (the view and its arguments, never its data) to the
  study's Home tab, per user, study and tenant (`DATA_DIR/.../pins/{user}/{study}.json`). Home runs each pin again as
  the signed-in user whenever it opens, so it is live and blinding applies to whoever looks. Pins can be moved up and
  down, refreshed and unpinned (`/api/pins`).
- **Monitoring visit prep.** "Prepare my S01 visit" makes the `visit_prep` view: a checklist for one site of visits
  overdue or due now, open deviations, serious or ongoing AEs and serious events reported late, open queries, and
  the site's data quality gaps from the scorecard, with metric cards on top. Ticks are saved per user, tenant, study
  and site (`/api/prep`, `.../prep/{user}/{study}/{site}.json`), so a pinned or replayed checklist shows them. The
  deviations and visits due panels for one site have a "Prepare a visit" button too.
- Turn it off with `A2UI_ENABLED=false`. The renderer bundle `static/vendor/a2ui/a2ui.min.js` is built from
  `vendor-src/a2ui` (`./build.sh`, needs Node) and committed like the other vendored libraries; the app has no JS build.

## Findings

Every rule result is kept as a finding, so a problem has a history instead of being worked out again on each question.
A finding is one rule about one record (its focus): the same problem found again is the same finding. Each has a
status (`open`, `actioned`, `resolved`, `dismissed`), a severity, the rule's detail, when it was first and last seen,
and links in the graph to the record it is about (`ABOUT`) and to the other records the rule matched (`EVIDENCE`,
from the evidence keys each rule in `core/rules/rules.yaml` returns).

The rules run, and their results are compared with the stored findings, when the app starts, after a study is loaded
or the database rebuilt, every day at 00:05 (`CT_TIMEZONE`), and when an admin calls `POST /api/findings/refresh`.
A result not seen before opens a finding, a stored one no longer found is resolved, and a resolved one found again is
reopened. Each run is recorded per study (`FindingRun`: when, as of which date, what triggered it, how many opened,
reopened and resolved). Findings and runs are the app's own records: loading a bundle never touches them, a rebuild
keeps them, and deleting a study deletes its findings. Actioned and dismissed come with the actions on findings
(raise a query, flag a deviation, dismiss), which are not built yet; issues sent to the EDC will hang off a finding.

**Dates.** Live studies are evaluated as of today, so the daily run picks up what the calendar alone changes (a query
open more than 30 days, a visit window that closed, an SAE not reported in time). Demo studies keep the fixed date
`CT_AS_OF`, so their findings don't drift. Every tool result says which date it used (`as_of`), and the assistant is
told each study's date.

**Where to see them.** A study's Home tab opens with its findings panel: open, open violations, new and resolved by the
last run (each card filters the table), and every finding with its status, rule, subject, record and dates; a row with
a subject opens it. The study overview panel has a Findings button, and in chat "what's new since yesterday?" shows
the same panel. `GET /api/findings?study=X` returns them as JSON. Blinded users see the rules that would unblind
(arm, product or planned dose) without their detail or evidence, as in `run_rule_checks`.

## Amendment What-If

Test a draft protocol amendment against the study's own data before approving it. A draft is a **delta**
(`core/amendments/delta.schema.json`): visit window changes, activities added to or removed from a visit, visits added
or removed, a planned dose per arm, eligibility criteria, and the date the new version takes effect.

`POST /api/whatif` (admins) with a delta runs it in a sandbox:

1. `importer/import_study.py --amend` (core `loaders/amend.py`) copies the study's current version into a new
   protocol version that supersedes it and applies the changes, as a delta bundle.
2. A scratch embedded ArcadeDB under `DATA_DIR/tenants/<id>/whatif/<run>` is loaded with the study's bundle and every
   rule runs (baseline), as of the date the study's findings use.
3. The delta bundle is loaded and visits on or after the effective date are bound to the new version (**forward**);
   the rules run again, and the impact queries (`core/amendments/impact.cypher`) list subjects to re-consent and
   remaining procedures per site, old version against new.
4. The window changes are written onto earlier versions (**hindsight**) and the rules run a third time.
5. The scratch database is deleted. The live graph, its findings and its load lock are never touched; one what-if
   runs per tenant at a time. Studies loaded outside the app have no bundle and can't be simulated.

Amendments are not retroactive, so results keep two lenses apart: *new findings* (forward: what the decision costs)
and *would have avoided* (hindsight: evidence for the change, never a claim that live findings close). Findings are
compared by rule and focus, the identity the findings store uses. Blinded users get no planned doses and no findings
of unblinding rules (a dose change's findings would show which subjects are on that arm).

Each run is saved with its delta, data as-of date, core commit, who ran it and the results, in
`DATA_DIR/tenants/<id>/whatifs/<study>/<id>.json`. `GET /api/whatif?study=ID` lists a study's runs and
`GET /api/whatif/{id}` returns one; anyone who can see the study can view them. The **amendment impact** panel
(view `amendment_impact`, returned with each run) draws a saved run: cards for findings the change would have avoided,
new findings, subjects to re-consent, added procedures and window moves, each filtering one table; a row with a
subject opens it in the drawer with the draft's effects on them (`whatif_subject`). Pinning it to Home keeps that run.

**Drafting in chat.** For admins the chat also has `propose_amendment` (not offered over `/mcp`). The model turns a
plain-language change into a delta (visit and activity names are matched to their OIDs); the server checks it against
the study's current protocol version (visits and activities exist, day 0 doesn't move, the effective date is after
the current version's, dose changes only for unblinded users), saves it as a draft in
`DATA_DIR/tenants/<id>/whatifs/<study>/drafts/<id>.json` and shows it as the **draft amendment** panel
(`amendment_draft`): one editable row per change, with what the protocol has now. The tool never runs the sandbox.
**Run what-if** sends the edited delta (`run_whatif` on `/api/ui/action`, admins only); the server checks it again,
runs it, records the run on the draft and answers with the impact panel. A chat that is opened again draws its drafts
from the saved file, so they show the latest edits and runs.

**Comparing and watching.** An impact panel has **Compare with …** buttons for the study's three latest other runs;
the compare panel (`whatif_compare`) sets each measure of the two runs side by side and says when their data as-of date,
base version or core commit differ. Once an amendment is loaded as a real protocol version, Home shows **Transition
Watch** (`transition_watch`, read from the live graph): active subjects not yet re-consented to the version in effect
(the same `reconsent` query the what-if uses), visits held on or after its effective date under an older version, and
each site's share re-consented. A site is lagging when it is more than 5 points below the study's share or has visits
under an older version. A study with one version in effect shows nothing.

Check the sandbox against the planted deltas the core verifier also checks (`core/amendments/planted`):

```bash
cd app && mvn -q compile dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp target/classes:$(cat cp.txt) org.openct.chat.WhatIf --check ../core/amendments/planted
```

A run on SYN-NEURO-301 takes about 20 s.

## Demo study

A fresh install opens with demo data already loaded, so people can explore before they bring their own: the startup
bundle in the jar, which holds SYN-NEURO-301 (synthetic: 260 subjects at 8 sites) and CDISC's LZZT pilot design
(H2Q-MC-LZZT, design only). Both are labelled **Demo** in the sidebar, the Studies page and the chat, and the
assistant is told they're demo data. In a hosted install every tenant gets its own copy when its database is created.

Once real studies exist, an admin can **Hide** a demo study (its data stays, but it leaves the sidebar and the
assistant's list of studies; **Show** brings it back) or **Delete demo**, which removes both demo studies (they were
loaded together) and rebuilds the tenant's database from its other studies. The demo stays gone after restarts; a
restart with `LOAD_ON_START=always` loads it again, keeping the studies added in the app. Hide and delete work the same
for studies added with New study. A custom `BUNDLE` isn't labelled as demo unless `DEMO_BUNDLE=true`.

An install from an earlier version keeps its database: studies the startup bundle holds are recognised as the demo,
and any others it holds are recorded as loaded outside the app, which can't be deleted from the app until a restart
with `LOAD_ON_START=always`.

## New study

An admin adds a study from the **Studies** tab (or **New study** at the top), from the best source they have:

| Source | What it gives | After loading |
|---|---|---|
| USDM file (USDM 4 or 3.x JSON) | the full design: arms, epochs, visits with windows, day 0 | nothing to add |
| OpenStudyBuilder study id | the same, fetched as USDM from `OSB_API_URL` (with `OSB_TOKEN` if set) | nothing to add |
| ODM files from the EDC (1.3 or 2.0) | visits, forms, items, code lists, sites; 2.0 also arms, epochs and windows; clinical data files can come with the metadata | pick day 0 and add what's missing |
| Typed in | arms, epochs, visits, windows, day 0 | forms come with the first ODM data |

The importers stay in Python: the app runs `importer/import_study.py` (which uses the core's importers unchanged) as a
subprocess. It writes a bundle and a report; the app shows the report (what came in, record counts, the importers'
notes) and the **gaps screen**: the day-0 visit, a window per visit, arms, epochs and which epoch each visit is in.
"Apply and check again" runs the importer again with those filled in. **Load the study** adds the bundle to the
tenant's database next to its other studies; nothing else is wiped. A study ID that is already in the tenant is refused.
For a study added this way, **Design gaps** in the Studies tab reopens the gaps screen; reloading it rebuilds the
tenant's database from its studies' bundles, so nothing of the old design is left.

Everything about an import stays in `DATA_DIR/tenants/<tenant>/imports/<id>/`: the files as received, what was typed
in (and a USDM copy of it), the gaps filled in, each bundle and report. ODM files of loaded studies appear under the study's
Files button. Settings: `CT_PYTHON` (a Python 3 with `rdflib` and `pyyaml`; default `python3`), `CT_CORE_DIR` (default
`../core` next to the app), `CT_IMPORTER` (default `importer/import_study.py`), `IMPORT_MAX_MB` (200 per file),
`IMPORT_TIMEOUT_SECONDS` (600). The Docker image includes Python, the core and the importer.

Not built yet: uploading data into an existing study (it reuses these steps), matching visits between a USDM design
and ODM data that use different ids, and the field mapping screen. Sites and investigators are keyed by their own
id across studies in the model (`SITE|<id>`), so two studies that use the same site id share that site.

## Tenants

Every study, user, upload and setting belongs to a tenant, and each tenant has its own graph database. A self-hosted
install has one tenant, `default`, and nothing to set up. A hosted install lists more in `TENANTS` and puts each user in
one with `tenant:username` in the users file; both run the same code, and every page, tool and MCP call answers
from the signed-in person's tenant only.

```bash
TENANTS="acme:Acme Pharma,globex:Globex Bio"
# APP_USERS_FILE
acme:alice   admin      alice-password
acme:bob     blinded    bob-password
globex:carol unblinded  carol-password
```
People sign in with the bare username (`alice`), so usernames must be unique across tenants. `APP_USER` and the MCP
tokens (`MCP_TOKEN`, `MCP_TOKEN_UNBLINDED`) belong to the default tenant; OAuth sign-ins to `/mcp` see the user's own tenant.

Each tenant keeps `DATA_DIR/tenants/<id>/`: `studies.json` (which studies it holds and the bundle each came from),
`settings.json` and its embedded database in `graph/`. The default tenant's embedded database stays in
`DATA_DIR/graph`, where earlier versions kept it, so an existing install carries on without reloading. In remote mode
the default tenant uses `ARCADEDB_DATABASE` and every other tenant `ARCADEDB_DATABASE_<id>` (for example
`trialconduct_acme`), which the app creates on the server through its HTTP API the first time it starts.

A new tenant's empty database gets the startup bundle on its first start. A database that already has studies (from an
earlier version or the Python loaders) is left alone, and its studies are recorded with no bundle, so the app can't
load them again on its own; restart once with `LOAD_ON_START=always` to reload them from the startup bundle. Not built
yet: sign-up, a tenant admin console, switching tenants and per-tenant quotas.

## Embedded or remote database

By default (`GRAPH_MODE=embedded`) ArcadeDB runs inside the app and keeps the graph in `DATA_DIR/graph`: one process,
nothing else to run. That's the self-hosted setup and it behaves as it always has.

With `GRAPH_MODE=remote` the app connects to an ArcadeDB server over Bolt instead, with the same `ARCADEDB_*`
settings the Python tools in `core/` use (`core/graphdb.py`), so both can share one server. Each app instance uses one
database (`ARCADEDB_DATABASE`); a hosted setup can give each tenant its own database. The server needs the Bolt
plugin, as in the main README's `docker run` for `arcadedb-ct`. To point the app at that container:
```bash
GRAPH_MODE=remote ARCADEDB_PASSWORD=ctdemo2026 java -jar target/open-ct-chat.jar
# the log says: graph: ArcadeDB server at bolt://localhost:7687, database trialconduct
```
From inside Docker use the server's name or `host.docker.internal` in `ARCADEDB_URI`, not `localhost`.

Loading the bundle works the same way in both modes, with one safeguard for remote databases, which may be shared:
- `LOAD_ON_START=auto` (the default) fills the database from the bundle only if it has no subjects, so a new, empty
  tenant database gets the study data and a database that already has data (for example one the Python loaders
  filled) is left alone.
- `LOAD_ON_START=never` never loads.
- `LOAD_ON_START=always` deletes everything in the database and reloads it. In remote mode the app refuses to start
  with this setting unless `ARCADEDB_ALLOW_WIPE=true` is also set.

Tool queries run in a transaction that is always rolled back in both modes. If the server can't be reached or the
login is wrong, the app stays up and `/api/health` shows `"phase": "error"` with the reason.

## Updating the data

The bundle is produced by the Python loaders in the core submodule (the ODM/FHIR/CSV parsing and the rules are verified
there). Run these from the trial-conduct folder, then `cd app` for Docker:
```bash
python3 core/synth/generate.py            # or point the exporter at your own files
python3 core/loaders/export_bundle.py     # writes the bundle and copies the ODM files (+ manifest) into the jar's resources
docker compose down -v && docker compose up -d --build   # -v drops the old database so the new bundle loads
```
The business rules are read from `../core/cypher/checks.cypher` (the core submodule) at build time, so a rebuild picks up rule changes.

To browse the graph while developing, load the same data into an ArcadeDB server (see the main README) and use its
Studio at http://localhost:2480; the app's embedded database has no network port. Or run the app with
`GRAPH_MODE=remote` against that server, and Studio shows exactly what the app sees.

## Licence note

The app is under the Business Source License 1.1 (see the [LICENSE](../LICENSE) at the repository root). The embedded
database is ArcadeDB (Apache 2.0). Everything the jar ships in `lib/` is under a permissive licence:
Apache 2.0 (ArcadeDB, Lucene, Jackson, the Neo4j Java driver used as the Bolt client for remote mode, Netty, Reactor
and most others), the Universal Permissive License (the GraalVM libraries
ArcadeDB uses for scripting), BSD (ANTLR), MIT (SLF4J), EPL 2.0 or EDL 1.0 (JTS) and the Unicode licence (ICU4J).
None is copyleft; keep the libraries' notices with any copy you distribute. The full list is in
[THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md).
The page's A2UI renderer bundle is Apache 2.0 (A2UI, signal-polyfill), BSD-3-Clause (Lit) and MIT (Zod); its notices
are kept at the end of `a2ui.min.js`.

## Files

`src/main/java/org/openct/chat/`: `App.java` (config, HTTP, chat loop, OpenAI), `Db.java` (the database interface), `EmbeddedDb.java`
(embedded ArcadeDB), `RemoteDb.java` (an ArcadeDB server over Bolt),
`BundleLoader.java`, `Tools.java`, `Access.java` (users, blinded/unblinded), `Mcp.java` (the `/mcp` endpoint),
`OAuth.java` (sign-in for MCP connectors), `Views.java` (A2UI panels), `Workspace.java` (pins and visit prep ticks). `src/main/resources/static/`: the chat page,
`a2ui-catalog.js`, and the vendored libraries (marked, DOMPurify, Cytoscape.js, the A2UI renderer).
