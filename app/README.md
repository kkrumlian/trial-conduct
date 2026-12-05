# Trial Conduct Chat (Java)

A chat interface to the clinical trials graph that uses the OpenAI API, and a remote MCP server for Claude, ChatGPT
and other MCP clients. One Java process holds everything:

- **Embedded ArcadeDB 26.11** (Apache 2.0) runs inside the app (no separate database) and answers openCypher with
  its native Cypher engine. The database lives in `DATA_DIR/graph`.
- **Study data loads on first start** from a bundle inside the jar (`src/main/resources/bundle/ct-graph.json.gz`).
  An empty database is filled automatically (about 5 s); later starts skip the load.
- **15 read-only tools** (`Tools.java`), ported from `agent/ct_mcp_server.py` with the same Cypher. Tested to return
  identical output to the Python tools on the same data. Tool queries run in transactions that are always rolled back.
- **OpenAI function calling** (Chat Completions): the model picks tools, the app runs them and streams each step to the page.
- **Chat page** with the lookups behind every answer, protected by a login when `APP_PASSWORD` is set.
- **Graph tab**: one subject's records as a graph (rings = hops from the subject) and each rule finding replayed
  hop by hop along the relationships that prove it. Answers in the chat that look at a subject link straight to it
  (`/#graph/S08-1003`). Drawn with Cytoscape.js (MIT).
- **ODM files tab**: the CDISC ODM files the graph was loaded from, exactly as received, with a summary of each,
  an indented and coloured XML view, search within a file or across all files, and download.
- **Remote MCP server** at `/mcp` (Streamable HTTP) with OAuth sign-in or bearer tokens, so people can add Trial
  Conduct as a custom connector in Claude or ChatGPT. See **[MCP.md](MCP.md)** for setup and how to connect.
- **Blinded and unblinded users.** Blinded users don't get the dosing, drug accountability and Cypher tools, and arm
  assignment is hidden everywhere else (chat, MCP and the Graph tab). See [MCP.md](MCP.md#blinded-and-unblinded-access).
- **Study selector** at the top: every study in the graph, or "All studies". It scopes the chat (tools that take a
  `study` get the selected one unless the question names another study), the Graph tab's subjects and the ODM files
  tab. The choice is kept in the URL (`/?study=H2Q-MC-LZZT`, `?study=all`) and in the browser.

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

## Run without Docker (Java 21 + Maven)

```bash
cd app && mvn -q package -DskipTests
OPENAI_API_KEY=sk-... APP_PASSWORD=change-me java -jar target/open-ct-chat.jar     # needs target/lib next to the jar
```

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `OPENAI_API_KEY` | (none) | your key; without it the chat page is off and the rest (Graph, ODM files, `/mcp`) still works |
| `OPENAI_MODEL` | `gpt-4.1` | any chat model with function calling on your account |
| `OPENAI_BASE_URL` | `https://api.openai.com/v1` | for Azure OpenAI or a gateway that speaks the same API |
| `APP_USER` / `APP_PASSWORD` | `admin` / (none) | browser login; set a password before exposing the app |
| `APP_USER_ROLE` | `unblinded` | that user's access: `blinded` or `unblinded` |
| `APP_USERS_FILE` | (none) | more users, one per line: `username role password` |
| `MCP_*`, `PUBLIC_URL`, `CT_STUDY` | | the MCP endpoint, its sign-in and default study: see [MCP.md](MCP.md#settings) |
| `CT_AS_OF` | `2026-11-27` | "today" for overdue visits and query age (the synthetic data's date) |
| `DATA_DIR` | `./data` (`/data` in Docker) | the embedded database (`graph/`), the OAuth signing key and, if you put it there, the users file |
| `LOAD_ON_START` | `auto` | `auto` loads into an empty database, `always` wipes and reloads, `never` skips |
| `BUNDLE` | (bundle in the jar) | path to a different `.json.gz` bundle |
| `MAX_TOOL_ROUNDS`, `MAX_TOOL_CHARS` | `8`, `60000` | limits per question |
| `SOURCES_DIR` | (copies in the jar) | a folder of ODM files + `manifest.json` to show in the ODM tab instead |
| `ENABLE_TOOL_ENDPOINT` | `false` | `POST /api/tool-test` runs one tool without the model (testing only; respects the caller's blinding) |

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
Studio at http://localhost:2480; the app's embedded database has no network port.

## Licence note

The embedded database is ArcadeDB (Apache 2.0). Everything the jar ships in `lib/` is under a permissive licence:
Apache 2.0 (ArcadeDB, Lucene, Jackson and most others), the Universal Permissive License (the GraalVM libraries
ArcadeDB uses for scripting), BSD (ANTLR), MIT (SLF4J), EPL 2.0 or EDL 1.0 (JTS) and the Unicode licence (ICU4J).
None is copyleft, so the app can be distributed as a closed-source product; keep the libraries' notices with it.

## Files

`src/main/java/org/openct/chat/`: `App.java` (config, HTTP, chat loop, OpenAI), `Db.java` (embedded ArcadeDB),
`BundleLoader.java`, `Tools.java`, `Access.java` (users, blinded/unblinded), `Mcp.java` (the `/mcp` endpoint),
`OAuth.java` (sign-in for MCP connectors). `src/main/resources/static/`: the chat page and its two libraries (marked, DOMPurify).
