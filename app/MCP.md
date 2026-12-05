# Trial Conduct as a remote MCP server

The Java app serves its read-only tools over MCP at **`/mcp`**, so people can use Trial Conduct from Claude,
ChatGPT, Claude Code or any other MCP client, with the same tools and answers as the chat page. The data never
leaves your server except as tool results sent to the client the person connected.

- **Transport:** MCP Streamable HTTP, stateless. Every request is a `POST` answered with one JSON response; there is
  no session and no server-to-client stream (`GET /mcp` returns 405, which the spec allows).
- **Tools:** the 15 tools in `Tools.java`, all marked read-only. Blinded connections get 12 (see below).
- **No OpenAI key needed.** Leave `OPENAI_API_KEY` unset for an MCP-only deployment: the chat page says it's off,
  and the Graph and ODM files tabs and `/mcp` keep working.
- The Python server (`agent/ct_mcp_server.py`, stdio) stays for local development against an ArcadeDB server.

## Sign-in: OAuth or a token

| | OAuth (recommended) | Static bearer token |
|---|---|---|
| Works with | Claude (claude.ai, desktop, mobile), ChatGPT, Claude Code, MCP Inspector | Claude Code, Claude API, MCP Inspector, scripts. **Not** claude.ai or ChatGPT connectors: their UI can't send a custom header |
| Who is it? | Each person signs in with their own Trial Conduct account; the log shows their name on every tool call | Everyone with the token is the same caller (`token:blinded` or `token:unblinded`) |
| Blinded or unblinded | The person's role, and they choose at sign-in whether this connection includes unblinded tools | Two tokens: `MCP_TOKEN` (blinded) and `MCP_TOKEN_UNBLINDED` |
| Revoking | Remove the user (or make them blinded) and restart: their tokens stop working at once. Rotating the signing key signs everyone out | Change the token and restart; every client must be updated |
| Setup | Turned on automatically when the app has users (`APP_PASSWORD` or `APP_USERS_FILE`); needs HTTPS and a public URL | Set an env variable |

Use OAuth for people. Use a token for an internal service or a quick test, and treat it like a password: anyone
holding it gets that access, and it doesn't expire.

**How OAuth works here.** The app is its own small OAuth 2.1 authorization server: discovery
(`/.well-known/oauth-protected-resource`, `/.well-known/oauth-authorization-server`), dynamic client registration
(`/oauth/register`), the authorization-code flow with PKCE (S256), and refresh tokens. Access tokens last an hour,
refresh tokens 30 days. Nothing is stored: client IDs, codes and tokens are signed with a key in `DATA_DIR`
(`oauth-signing.key`, or `MCP_SIGNING_KEY`). Registration only accepts redirect addresses on Claude, ChatGPT and
localhost (`MCP_OAUTH_REDIRECT_HOSTS`), so a look-alike app on another domain can't collect codes.

If your company already has single sign-on (Okta, Entra ID, Google), the next step would be to send the sign-in page
to it instead of the app's own passwords. That isn't built yet.

## Blinded and unblinded access

Every user is `blinded` or `unblinded`. Blinded access:

- hides `subject_dosing`, `drug_accountability` and `read_query` (free Cypher could query anything);
- shows a subject's arm as `"blinded"` in `subject_timeline` and `adverse_events`, and drops the by-arm counts;
- hides the finding text of rules that name an arm, a product or a planned dose (`dose-wrong-product`,
  `kit-wrong-product`, `visit-wrong-arm` and the other dose rules); counts and record keys stay;
- removes arm nodes and the arm finding from the Graph tab;
- tells the model the user is blinded and not to infer treatment.

The same rules apply to the chat page. Unblinded users get everything, and on an OAuth connection only if they tick
"Include unblinded tools" when they sign in.

**Know the limit.** A protocol that schedules visits or forms for only some arms gives the arm away through the
schedule itself. The synthetic study does this on purpose: `SE.PK` is only for the 50 mg arm, so a subject with a
PK visit is on 50 mg. Blinded access doesn't hide visits. Real double-blind protocols avoid arm-specific visits;
check yours before relying on blinded access.

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `MCP_ENABLED` | `true` | serve `/mcp` and the OAuth endpoints |
| `APP_USER` / `APP_PASSWORD` / `APP_USER_ROLE` | `admin` / (none) / `unblinded` | the first user (also the chat login) |
| `APP_USERS_FILE` | (none) | more users, one per line: `username role password` (role `blinded` or `unblinded`; password is the rest of the line). Keep the file readable only by the app |
| `MCP_TOKEN`, `MCP_TOKEN_UNBLINDED` | (none) | static bearer tokens, blinded and unblinded |
| `MCP_OAUTH` | `true` | set `false` to accept tokens only |
| `PUBLIC_URL` | (from the request) | the address people reach the app at, e.g. `https://trials.example.com`; set it behind a proxy that doesn't send `X-Forwarded-Proto`/`X-Forwarded-Host` |
| `MCP_OAUTH_REDIRECT_HOSTS` | `claude.ai,claude.com,chatgpt.com,chat.openai.com,localhost,127.0.0.1` | where OAuth clients may send codes (`*` for anywhere) |
| `MCP_SIGNING_KEY` | (generated in `DATA_DIR`) | key for client IDs and tokens; changing it signs everyone out |
| `MCP_ALLOW_ANONYMOUS` | `false` | allow `/mcp` with no sign-in (blinded); local testing only |
| `MCP_ALLOWED_ORIGINS` | (none) | extra browser origins allowed to call `/mcp` (same origin and localhost are always allowed) |
| `CT_STUDY` | (none) | default study for tools that take a `study`, as in the Python server; also the page's default study |

A connector can also pick its own default study by adding it to the URL: `https://trials.example.com/mcp?study=SYN-NEURO-301`.

## Put it on the internet

Claude and ChatGPT connect from their own servers, so `/mcp` must be reachable over public **HTTPS**. Put a reverse
proxy in front, for example Caddy:

```
trials.example.com {
    reverse_proxy localhost:3000
}
```

and set `PUBLIC_URL=https://trials.example.com`. For a quick trial from a laptop, a tunnel works too
(`cloudflared tunnel --url http://localhost:3000`, then set `PUBLIC_URL` to the address it prints and restart).

## Connect from Claude

**claude.ai, Claude desktop and mobile** (paid plans; on Team and Enterprise an owner adds it for the organization first):

1. Settings → Connectors → **Add custom connector**.
2. Name: `Trial Conduct`. URL: `https://trials.example.com/mcp` (add `?study=...` to pin a study).
3. Leave the OAuth client ID and secret empty: Claude registers itself.
4. Click **Connect**. A Trial Conduct sign-in page opens. Sign in, tick unblinded tools only if you need them and
   your account allows it, and press **Sign in and allow**.
5. In a chat, turn the connector on from the tools menu and ask, for example, "Which visits are overdue at site S03?"

**Claude Code:**

```bash
# OAuth: run /mcp inside Claude Code afterwards and pick "Authenticate"
claude mcp add --transport http trial-conduct-mcp https://trials.example.com/mcp

# or a static token
claude mcp add --transport http trial-conduct-mcp https://trials.example.com/mcp --header "Authorization: Bearer $MCP_TOKEN"
```

**Claude API** (MCP connector): pass the server in `mcp_servers` with
`"url": "https://trials.example.com/mcp"` and `"authorization_token": "<MCP_TOKEN>"`.

## Connect from ChatGPT

Custom MCP connectors need developer mode (Plus and Pro for individuals; on Business, Enterprise and Edu an admin
must allow it). The menu names change from time to time; this is the current path:

1. Settings → Apps & Connectors → Advanced settings → turn on **Developer mode**.
2. Settings → Apps & Connectors → **Create**.
3. Name: `Trial Conduct`. MCP server URL: `https://trials.example.com/mcp`. Authentication: **OAuth**
   (ChatGPT registers itself; leave client ID and secret empty).
4. Tick that you trust the app and create it. ChatGPT opens the Trial Conduct sign-in page: sign in and allow.
5. In a chat, pick developer mode / the Trial Conduct connector from the tools menu and ask your question.

All tools are marked read-only, so ChatGPT shouldn't ask for confirmation before each call.

## Test it

```bash
# what the server says about itself
curl -s https://trials.example.com/.well-known/oauth-protected-resource/mcp

# a full check with the official MCP Python client: tokens, blinding, and the OAuth flow a connector runs
python agent/remote_mcp_test.py https://trials.example.com/mcp \
    --token "$MCP_TOKEN" --unblinded-token "$MCP_TOKEN_UNBLINDED" \
    --user cra:<password> --unblinded-user admin:<password>
```

MCP Inspector works too: `npx @modelcontextprotocol/inspector`, transport "Streamable HTTP", URL `.../mcp`,
and either OAuth or an `Authorization: Bearer` header.

## What gets logged

Each connection and tool call is written to the app log with the user, their access and the arguments, e.g.
`mcp: cra (blinded) visits_due {"site":"S03"} -> 2410 chars in 35 ms`. Results aren't logged.
