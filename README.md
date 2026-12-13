# Trial Conduct

**An evidence-linked quality and conduct layer for clinical trials, built on CDISC and HL7 standards.**

Study design standards (CDISC USDM, OpenStudyBuilder, HL7 FHIR) describe what a trial *should* do. Trial Conduct
models what actually *happened* (visits, consents, collected values, deviations, adverse events, doses and kits)
and checks the two against each other with an open library of business rules. An AI assistant can then answer
trial-operations questions such as "Which visits are overdue at site S03?" and show the records behind each answer.

Everything in this folder is a working draft, version 0.1.0 plus unreleased changes (see [CHANGELOG.md](CHANGELOG.md)).
All study data is fictional or synthetic.

**Try it:** [Open the live demo](https://demo.trialconduct.com/). Its study data is synthetic.

## Repositories

The project is split across two git repositories:

- **[trial-conduct-core](https://github.com/kkrumlian/trial-conduct-core)** (**Apache 2.0**): the model—ontology,
  rules, Cypher queries, importers, synthetic data and the validation suite.
- **[trial-conduct](https://github.com/kkrumlian/trial-conduct)** (this repo; **BSL 1.1**): the Java web app (`app/`),
  remote MCP server and deploy files. It includes `core/` as a submodule, pinned to a specific core commit.
  See the [application license](LICENSE) and [core license](https://github.com/kkrumlian/trial-conduct-core/blob/main/LICENSE).

If the core model is useful, [star the core repository](https://github.com/kkrumlian/trial-conduct-core) to follow updates.

```bash
git clone --recurse-submodules git@github.com:kkrumlian/trial-conduct.git   # app and pinned core in one step
git submodule update --init                                                 # if you cloned without --recurse-submodules
```

To change the core, edit and commit in trial-conduct-core (or inside `core/`, which is a full clone of it) and push.
The app keeps using the pinned version until you move it:

```bash
git submodule update --remote core      # move core/ to the latest trial-conduct-core main
git add core && git commit -m "Update core to <short sha>"
```

## What's included

- **An ontology in four modules** in `core/` (OWL/Turtle, 58 classes, 93 reference codes):

  | Module | File | Covers |
  |---|---|---|
  | design | `ct.ttl` | study, protocol versions (amendments), arms, epochs, planned visits, timing windows, anchor visit (day 0), planned and scheduled activities, ODM form, item and code-list definitions |
  | conduct | `ct-conduct.ttl` | subjects, informed consent per protocol version, visit occurrences with study day, form instances, item values, audit trail, protocol deviations, data queries |
  | safety | `ct-safety.ttl` | adverse events (severity, seriousness, causality, outcome, action taken), safety reports to sponsor, regulator and ethics committee |
  | dosing | `ct-dosing.ttl` | products, dosing regimen per arm and protocol version, doses given and missed, kits, lots, drug accountability |

- **69 business rules** written once in `core/rules/rules.yaml` and compiled to both SHACL (for RDF data) and openCypher (for
  the graph database, ArcadeDB). A parity test checks that both versions agree. Examples: visit out of window, visit before consent, no
  re-consent after an amendment, serious event reported late, SUSAR past its deadline, kit dispensed while expired.
- **Importers behind one plugin layer** (`core/loaders/formats/`): CDISC USDM 4 (and 3.x), OpenStudyBuilder (through its
  USDM API), HL7 FHIR Vulcan Schedule of Activities, CDISC ODM 1.3.2 and 2.0, SDTM AE/DV/EX/EC/DA (Dataset-JSON or CSV),
  FHIR R5 AdverseEvent and MedicationAdministration, CDASH AE forms in ODM, and CSV exports from CTMS, IRT and safety
  databases. One exporter: USDM 4, validated against CDISC's schema.
- **A synthetic study**, SYN-NEURO-301 (260 subjects, 8 sites, 1,698 visits, 16,408 values, 302 adverse events, 919 doses,
  974 kits), exported in the formats real systems produce, with known problems planted in it. A verifier checks that
  every rule finds exactly what was planted. CDISC's own LZZT pilot protocol is loaded from USDM as a second study.
- **A web app** (`app/`, Java with ArcadeDB embedded, one Docker container):
  - a chat page that answers questions using 15 read-only tools (through the OpenAI API, optional);
  - a **sidebar of studies**, each with its own saved chats, like projects in ChatGPT or Claude;
  - a **Graph tab** that shows one subject's records and replays each rule finding along the records that prove it;
  - each study's **files**, exactly as received, and its settings;
  - a **remote MCP server**, `trial-conduct-mcp`, at `/mcp` (Streamable HTTP), so people can add Trial Conduct as a
    connector in Claude, ChatGPT or Claude Code, with OAuth sign-in (or bearer tokens) and **blinded and unblinded users**.
- **A validation suite** (`core/validation/`): reasoner consistency, quality budgets, a failing and a passing test for every
  rule, competency questions, and coverage notes for each standard.

## Quick start

Requires Python 3.10 or later. The web app needs Docker, or Java 21 and Maven.

### 1. Validate the model and the example study

```bash
pip3 install rdflib pyshacl pyyaml owlready2 neo4j    # neo4j = the Bolt client library ArcadeDB speaks; no Neo4j server
cd core
python3 validate.py --as-of 2026-11-27       # example study against the shapes and rules
python3 validation/run_all.py                # reasoner, budgets, rule tests, competency questions
```

### 2. Run the web app (chat, Graph, studies and their files, MCP)

The synthetic and LZZT studies are bundled in the app and load on first start.

```bash
cd app
cp .env.example .env          # set APP_PASSWORD; OPENAI_API_KEY only if you want the chat page
docker compose up -d --build
docker compose logs -f        # wait for "ready: 260 subjects", then open http://localhost:3000 (user admin)
```

Without Docker: `cd app && mvn -q package -DskipTests && APP_PASSWORD=change-me java -jar target/open-ct-chat.jar`.
Settings, deployment and the data bundle: [app/README.md](app/README.md).

### 3. Connect Claude or ChatGPT over MCP

**Claude Code on the same machine** needs no HTTPS. With the app running on port 3000:

```bash
claude mcp add --transport http trial-conduct-mcp http://localhost:3000/mcp
```

Then, inside Claude Code, run `/mcp`, pick **trial-conduct-mcp** and choose **Authenticate**. A browser tab opens the
app's sign-in page: sign in with an app user (`APP_USER` / `APP_PASSWORD`), tick "Include unblinded tools" only if you
need dosing, drug accountability and Cypher queries, and press **Sign in and allow**. `/mcp` then shows the 15 tools.
Add `-s user` to the `claude mcp add` command to use it from every folder, and `?study=SYN-NEURO-301` to the URL to
pin a default study. If you have a legacy `open-ct` stdio entry, remove it with `claude mcp remove open-ct`.

**claude.ai, Claude desktop, ChatGPT or another machine** connect from the internet, so the app needs a public HTTPS
address (a reverse proxy, or a tunnel such as `cloudflared tunnel --url http://localhost:3000`). Set `PUBLIC_URL` to
that address, restart, and add `https://<your-host>/mcp` as a custom connector.

Sign-in options, blinded access and step-by-step instructions for Claude and ChatGPT: [app/MCP.md](app/MCP.md).

### 4. Load data into your own ArcadeDB server (optional)

For browsing the graph or loading your own data, ArcadeDB (Apache 2.0) runs openCypher natively and speaks Bolt when its
Bolt plugin is enabled. The Python loaders use the connection settings in [core/graphdb.py](core/graphdb.py).
Use a database you can wipe: loading clears it.

```bash
docker run -d --name arcadedb-ct -p 2480:2480 -p 7687:7687 -v arcadedb-ct:/home/arcadedb/databases \
  -e JAVA_OPTS="-Xmx1g -Darcadedb.server.rootPassword=ctdemo2026 -Darcadedb.server.defaultDatabases=trialconduct[root] -Darcadedb.server.plugins=Bolt:com.arcadedb.bolt.BoltProtocolPlugin" \
  arcadedata/arcadedb:26.11.1
export ARCADEDB_PASSWORD=ctdemo2026      # ARCADEDB_URI defaults to bolt://localhost:7687, ARCADEDB_DATABASE to trialconduct
cd core
python3 synth/generate.py      # writes synth/out: FHIR, ODM, SDTM, CTMS/IRT/safety CSVs, truth.json
./synth/load.sh                # loads it
python3 synth/verify.py        # every rule must find exactly the planted problems
```

Browse in ArcadeDB Studio at http://localhost:2480 (user root), database `trialconduct`, query language Cypher.
To connect Claude Code, Claude or ChatGPT to the app's MCP server, see [app/MCP.md](app/MCP.md).

### Load your own protocol and data

Each input is `--in FORMAT=PATH` (`auto` detects the format); each output is `--export FORMAT=OUT`. From `core/`:

```bash
python3 loaders/load_dataset.py --list-formats
python3 loaders/load_dataset.py --in usdm=protocol.json --in odm="edc/*.xml" --in ctms=ctms/ --validate --db
python3 loaders/load_dataset.py --in osb=Study_000017 --export usdm=study.usdm.json   # needs OSB_API_URL (+ OSB_TOKEN)
```

Design comes from USDM 4, OpenStudyBuilder or FHIR Vulcan; collected data from ODM; site facts from CTMS CSVs;
adverse events from SDTM AE, FHIR AdverseEvent or ODM AE forms, with reporting facts from safety database CSVs; doses
and drug accountability from SDTM EX/EC/DA, FHIR MedicationAdministration and IRT CSVs. The older
`--fhir/--odm/--ctms/--ttl` flags still work. To show your data in the web app, export a bundle
(`core/loaders/export_bundle.py`) and rebuild it, as described in [app/README.md](app/README.md#updating-the-data).

### Add a format or a module

Formats are plugins in `core/loaders/formats/`: subclass `Importer` or `Exporter`, set `name`, implement `load()` or
`export()`, decorate with `@register`, then add the module to `BUILTIN`, list it in `OPEN_CT_FORMATS`, or publish it
under the `open_ct.formats` entry point. Extra libraries go in `requires`; a format whose libraries are missing shows
as unavailable without affecting the others. Ontology modules are listed once in `ct_files.py` (`MODULES`), so a new
module is a new `.ttl` file plus one line. Modelling conventions are in [core/MODELING-GUIDE.md](core/MODELING-GUIDE.md).

## Folder guide

Paths under `core/` come from the trial-conduct-core submodule.

| Path | What |
|---|---|
| `core/ct.ttl`, `core/ct-conduct.ttl`, `core/ct-safety.ttl`, `core/ct-dosing.ttl` | the ontology modules (source of truth); file lists in `core/ct_files.py` |
| `core/reference/`, `core/ct-shapes.ttl` | reference code lists and structural SHACL shapes |
| `core/rules/` | `rules.yaml` (the 69 rules), `build_rules.py` (compiles them), `rules-shacl.ttl`, `run_parity.py` |
| `core/cypher/` | generated property graph model, schema, rule checks (`checks.cypher`), example loader: [core/cypher/README.md](core/cypher/README.md) |
| `core/graphdb.py` | Bolt connection settings for the Python data loaders |
| `core/loaders/` | importers, the USDM exporter, `load_dataset.py`, `graph_writer.py`, `export_bundle.py` (data bundle for the app) |
| `core/loaders/formats/` | format registry and plugin adapters |
| `core/synth/` | synthetic study generator, loader and planted-truth verifier: [core/synth/README.md](core/synth/README.md) |
| `core/validation/` | validation suite and coverage notes per standard: [core/validation/README.md](core/validation/README.md) |
| `core/examples/`, `core/queries/` | small fictional sample study, SPARQL queries |
| `core/fixtures/` | public examples used in tests: HL7 Vulcan IG resources, CDISC USDM 4 LZZT example and schema, FHIR AdverseEvent IG example |
| `app/` | Java web app with embedded ArcadeDB, chat, Graph and ODM tabs, remote MCP: [app/README.md](app/README.md), [app/MCP.md](app/MCP.md) |

## Status (2026-12-04)

What has been checked:

- Ontology is consistent (HermiT); quality budgets are met and every class is exercised by an example or test.
- Rule tests: 85 failing fixtures each trigger their rule, 9 valid fixtures trigger nothing; SHACL and Cypher agree
  on all 95 test files.
- Competency questions: 29 of 29 pass, with 3 documented gaps.
- Synthetic study: all 70 checks (69 rules plus a business-key check) find exactly what was planted.
- USDM 4: CDISC's LZZT pilot loads (13 visits, 186 scheduled activities) and passes every design rule; exports
  validate against CDISC's USDM 4.0.0 schema and round trips lose nothing.
- The Java app exposes 15 read-only tools through the chat page and `/mcp`; blinded users see a restricted set.
- Claude Code connects to the app's `/mcp` on localhost through the OAuth sign-in.

Known limits:

- **Synthetic data only.** Nothing has been run on a real study. The importers are tested on our own synthetic
  exports and on public examples, not on exports from real EDC, CTMS, IRT or safety systems. OpenStudyBuilder has only
  been tried with saved files, not a live server, and ODM 2.0 timing is not yet checked against the XSD.
- **The rules need expert review.** Visit-window, consent, safety-reporting, deviation and drug-supply rules encode
  assumptions that clinical operations, drug safety and supply leads should confirm. The assumptions are listed in
  `core/validation/*-coverage.md`.
- **Blinding has a limit.** Blinded users don't see arms, doses or kits, but a protocol with visits for only some
  arms gives the arm away through the schedule (the synthetic study does this on purpose). See
  [app/MCP.md](app/MCP.md#blinded-and-unblinded-access).
- **Not modelled yet:** trial billing, subject-level eligibility assessments. MedDRA coding is licensed and not included.
- **No single sign-on yet**: the app has its own user list.

## Names that keep the old spelling

The project was called "Open CT" (Open Clinical Trials Ontology) until 2026-12-01. Names people see now say Trial
Conduct; identifiers stay as they were so existing data, bundles and integrations keep working: the namespace
`https://w3id.org/open-ct/ontology#` (prefix `ct:`), the Java package `org.openct`, the jar `open-ct-chat.jar`, the
bundle format `open-ct-bundle/1`, `OPEN_CT_FORMATS` and the `open_ct.formats` entry point.

## Licence

Trial Conduct uses separate licenses for the application and core:

- **The application** (this repository, outside `core/`) is under the [Business Source License 1.1](LICENSE). You may
  read, run and modify it, and use it in production for your own organisation's trials. You may not offer it to others
  as a hosted or managed service, or resell it. Each version converts to Apache 2.0 on its Change Date (2030-12-08 for
  this version). For a commercial licence, contact the licensor.
- **Trial Conduct Core** (`core/`: ontology, rules, importers, synthetic study) is under the
  [Apache License 2.0](core/LICENSE), with attributions in [core/NOTICE](core/NOTICE).
- **Third-party components** keep their own licences, all permissive: see [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
  The web app embeds ArcadeDB (Apache 2.0) and ships marked (MIT), DOMPurify (Apache 2.0 or MPL 2.0, used under
  Apache 2.0) and Cytoscape.js (MIT). The Python data loaders use the `neo4j` package only as a Bolt client library (Apache 2.0).
- `core/fixtures/vulcan/` and `core/fixtures/fhir-ae/` hold examples from HL7 implementation guides (CC0); `core/fixtures/usdm/`
  holds CDISC's USDM 4 example (CC-BY 4.0) and API schema (MIT): see [core/fixtures/usdm/README.md](core/fixtures/usdm/README.md).

Contributions need a DCO sign-off: see [CONTRIBUTING.md](CONTRIBUTING.md).
