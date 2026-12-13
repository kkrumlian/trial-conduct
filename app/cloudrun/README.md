# Public demo on Google Cloud Run

The demo runs as one Cloud Run service that **scales to zero** when nobody uses it and starts again on the next
request. Cloud Run's free tier covers a lightly used demo; set a budget alert anyway.

## What a visitor sees

1. The first request after an idle period starts the container. The HTTP port opens in under a second, so the
   visitor sees a **"Warming up the demo…"** page (`static/starting.html`) instead of a blank wait.
2. That page holds a request open on `GET /api/ready?wait=25` until the synthetic study has loaded (about 10 to 15
   seconds at 1 CPU), then reloads. Holding a request open matters on Cloud Run: CPU is only allocated while a request
   is in flight, so the load runs at full speed.
3. The sign-in page shows **Continue as demo user** (`DEMO_OPEN=true`). Links to `/login?demo` sign in straight away,
   which is what the project site's "Try the demo" button uses.

The disk is wiped on every restart, so the demo study loads fresh each time and nothing visitors do persists.

## Demo settings

| Variable | Default in deploy.sh | Meaning |
|---|---|---|
| `DEMO_USER` | `demo` | A shared user in the default tenant: unblinded, not an admin (can't add or delete studies). |
| `DEMO_PASSWORD` | unset | Optional. Without it the demo user can only come in through the demo button. |
| `DEMO_OPEN` | `true` | Shows "Continue as demo user" on the sign-in page. |
| `DEMO_WHATIF` | `true` (app default) | Lets the demo user run Amendment What-If; each run is a throwaway sandbox. |
| `CHAT_DAILY_LIMIT` | `100` | Chat questions per UTC day for the whole demo. |
| `CHAT_DAILY_LIMIT_PER_IP` | `15` | Chat questions per UTC day from one address. |
| `MCP_ENABLED` | `false` | The `/mcp` endpoint is off in the demo. |

The chat caps are counted in memory and reset when the container restarts, so they limit casual use rather than
guarantee a ceiling. **Also set a monthly spending limit on the OpenAI key** (platform.openai.com → Limits), and
ideally use a key made only for the demo.

`GET /api/ready` answers 200 when the data is loaded and 503 before; it allows any origin, so another site can poll it.

## Sign-in alerts (optional)

The app can send a push notification through [ntfy](https://ntfy.sh) each time someone signs in as the demo user,
with their IP address, time and browser (at most once per address every 10 minutes, `NTFY_REPEAT_MINUTES`). It is off
unless `NTFY_TOPIC` is set. Anyone who knows a topic on ntfy.sh can read it, so use a long random name and keep it in
Secret Manager:

```bash
topic="tc-demo-$(openssl rand -hex 16)"; echo "$topic"     # subscribe to this topic in the ntfy phone app
printf '%s' "$topic" | gcloud --project "$PROJECT" secrets create ntfy-topic --replication-policy=automatic --data-file=-
gcloud --project "$PROJECT" secrets add-iam-policy-binding ntfy-topic \
  --member "serviceAccount:$(gcloud projects describe "$PROJECT" --format='value(projectNumber)')-compute@developer.gserviceaccount.com" \
  --role roles/secretmanager.secretAccessor
app/cloudrun/deploy.sh deploy                               # picks up the secret when it exists
```

The sign-in page tells demo visitors that visits are logged with their IP address.

## Deploy

Prerequisites: a Google Cloud project with billing, and `gcloud` signed in (`gcloud auth login`).

```bash
export PROJECT=your-project-id          # REGION defaults to us-central1, which supports custom domains
app/cloudrun/deploy.sh setup            # once: APIs, image repository, secrets (asks for the OpenAI key and admin password)
app/cloudrun/deploy.sh deploy           # build with Cloud Build and deploy; prints the service URL
```

Service settings: 2 CPUs, 4 GiB, second-generation runtime, startup CPU boost, min 0 and max 1 instances, public (`--allow-unauthenticated`;
the app has its own sign-in). The admin user is `admin` with the password stored in Secret Manager.

### Budget alert

In the console, open Billing → Budgets & alerts → Create budget, scope it to the project, set $5 and keep the
50/90/100% email alerts. A budget alerts; it does not stop spending, which is why max instances is 1.

## Custom domain

Cloud Run domain mapping is free and issues the HTTPS certificate, but is only offered in some regions
(us-central1 is one). Verify the parent domain once, then map:

```bash
gcloud domains verify example.com        # opens Search Console; add the TXT record it shows
app/cloudrun/deploy.sh domain demo.example.com
```

Add the DNS records it prints (a CNAME to `ghs.googlehosted.com` for a subdomain) at your registrar.
