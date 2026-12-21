#!/usr/bin/env bash
# One-time setup, run in Google Cloud Shell: lets this repository's workflows ask Google for
# short-lived tokens as a service account. Creates no keys. Safe to run again.
# Usage: bash google-play-setup.sh <google-cloud-project-id>
set -euo pipefail

PROJECT=${1:?Usage: bash google-play-setup.sh <google-cloud-project-id>}
# Numeric ids: unlike names, nobody can take them over. (gh api repos/robansuini/thechas)
REPO_ID=1504868798
OWNER_ID=1525892
ACCOUNT="chas-play@$PROJECT.iam.gserviceaccount.com"
CONDITION="assertion.repository_id == '$REPO_ID' && assertion.repository_owner_id == '$OWNER_ID'"
CONDITION+=" && (assertion.ref == 'refs/heads/main' || assertion.ref.startsWith('refs/tags/v'))"

export CLOUDSDK_CORE_PROJECT=$PROJECT
POOL=(--location=global --workload-identity-pool=github)

gcloud services enable androidpublisher.googleapis.com iam.googleapis.com \
  iamcredentials.googleapis.com sts.googleapis.com

gcloud iam service-accounts describe "$ACCOUNT" >/dev/null 2>&1 ||
  gcloud iam service-accounts create chas-play --display-name="Chas releases to Play testers"
gcloud iam workload-identity-pools describe github --location=global >/dev/null 2>&1 ||
  gcloud iam workload-identity-pools create github --location=global --display-name="GitHub Actions"
gcloud iam workload-identity-pools providers describe thechas "${POOL[@]}" >/dev/null 2>&1 ||
  gcloud iam workload-identity-pools providers create-oidc thechas "${POOL[@]}" \
    --issuer-uri="https://token.actions.githubusercontent.com" \
    --attribute-mapping="google.subject=assertion.sub,attribute.repository_id=assertion.repository_id" \
    --attribute-condition="$CONDITION"

POOL_NAME=$(gcloud iam workload-identity-pools describe github --location=global --format="value(name)")
gcloud iam service-accounts add-iam-policy-binding "$ACCOUNT" \
  --role=roles/iam.workloadIdentityUser \
  --member="principalSet://iam.googleapis.com/$POOL_NAME/attribute.repository_id/$REPO_ID" >/dev/null

echo
echo "PLAY_SERVICE_ACCOUNT = $ACCOUNT"
echo "PLAY_WIF_PROVIDER    = $POOL_NAME/providers/thechas"
