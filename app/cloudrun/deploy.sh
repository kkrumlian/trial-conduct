#!/usr/bin/env bash
# Deploys the Trial Conduct demo to Google Cloud Run: scales to zero, at most one instance, a public
# "Continue as demo user" sign-in, and daily caps on chat questions. Run from anywhere in the repository.
#
#   app/cloudrun/deploy.sh setup     # once: enable APIs, create the image repository and the secrets
#   app/cloudrun/deploy.sh deploy    # build the image with Cloud Build and deploy it (run again for each release)
#   app/cloudrun/deploy.sh domain demo.example.com   # map a custom domain (us-central1 and a few other regions only)
#
# Settings (environment variables): PROJECT (required), REGION (us-central1), SERVICE (trial-conduct-demo),
# CHAT_DAILY_LIMIT (100), CHAT_DAILY_LIMIT_PER_IP (15). See app/cloudrun/README.md.
set -euo pipefail

PROJECT="${PROJECT:?set PROJECT to your Google Cloud project ID}"
REGION="${REGION:-us-central1}"
SERVICE="${SERVICE:-trial-conduct-demo}"
REPO="${REPO:-trial-conduct}"
CHAT_DAILY_LIMIT="${CHAT_DAILY_LIMIT:-100}"
CHAT_DAILY_LIMIT_PER_IP="${CHAT_DAILY_LIMIT_PER_IP:-15}"
ROOT="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
IMAGE="$REGION-docker.pkg.dev/$PROJECT/$REPO/app:$(git -C "$ROOT" rev-parse --short=12 HEAD)"
gc() { gcloud --project "$PROJECT" "$@"; }

secret() {   # creates the secret if missing, reading its value from the terminal (never from arguments or files)
  local name="$1" prompt="$2"
  if gc secrets describe "$name" >/dev/null 2>&1; then echo "secret $name exists"; return; fi
  read -rsp "$prompt: " value; echo
  printf '%s' "$value" | gc secrets create "$name" --replication-policy=automatic --data-file=-
}

case "${1:-}" in
  setup)
    gc services enable run.googleapis.com artifactregistry.googleapis.com cloudbuild.googleapis.com secretmanager.googleapis.com
    gc artifacts repositories describe "$REPO" --location "$REGION" >/dev/null 2>&1 \
      || gc artifacts repositories create "$REPO" --repository-format=docker --location "$REGION"
    secret openai-api-key "OpenAI API key (for the chat page)"
    secret app-password "Admin password for the demo (user admin)"
    number="$(gc projects describe "$PROJECT" --format='value(projectNumber)')"
    for s in openai-api-key app-password; do
      gc secrets add-iam-policy-binding "$s" --member "serviceAccount:$number-compute@developer.gserviceaccount.com" \
        --role roles/secretmanager.secretAccessor >/dev/null
    done
    echo "Setup done. Next: $0 deploy"
    ;;
  deploy)
    (cd "$ROOT" && git submodule update --init core)
    gc builds submit "$ROOT" --config "$ROOT/app/cloudrun/cloudbuild.yaml" \
      --substitutions "_IMAGE=$IMAGE,_CORE=$(git -C "$ROOT/core" rev-parse --short=12 HEAD)"
    # min 0 / max 1: free when idle, and never more than one instance's bill. The default TCP startup probe passes as
    # soon as the port opens (under a second), so the first visitor gets the "Warming up" page instead of a blank wait.
    secrets="OPENAI_API_KEY=openai-api-key:latest,APP_PASSWORD=app-password:latest"
    # optional push alert on each demo sign-in: the ntfy topic lives in Secret Manager (see README, "Sign-in alerts")
    if gc secrets describe ntfy-topic >/dev/null 2>&1; then secrets="$secrets,NTFY_TOPIC=ntfy-topic:latest"; fi
    gc run deploy "$SERVICE" --image "$IMAGE" --region "$REGION" \
      --min-instances 0 --max-instances 1 --cpu 2 --memory 4Gi --cpu-boost --execution-environment gen2 --concurrency 40 --timeout 300 \
      --allow-unauthenticated \
      --set-secrets "$secrets" \
      --set-env-vars "DEMO_USER=demo,DEMO_OPEN=true,CHAT_DAILY_LIMIT=$CHAT_DAILY_LIMIT,CHAT_DAILY_LIMIT_PER_IP=$CHAT_DAILY_LIMIT_PER_IP,MCP_ENABLED=false"
    gc run services describe "$SERVICE" --region "$REGION" --format 'value(status.url)'
    ;;
  domain)
    DOMAIN="${2:?give the domain, e.g. demo.example.com}"
    gcloud domains list-user-verified --project "$PROJECT" | grep -q "${DOMAIN#*.}" \
      || { echo "Verify ${DOMAIN#*.} first: gcloud domains verify ${DOMAIN#*.}"; exit 1; }
    gc beta run domain-mappings create --service "$SERVICE" --domain "$DOMAIN" --region "$REGION"
    gc beta run domain-mappings describe --domain "$DOMAIN" --region "$REGION" --format 'value(status.resourceRecords)'
    echo "Add the DNS records above at your registrar; the HTTPS certificate follows within about 15 minutes to a day."
    ;;
  *) sed -n '2,12p' "$0"; exit 1 ;;
esac
