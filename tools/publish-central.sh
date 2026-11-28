#!/usr/bin/env bash
set -euo pipefail
api=https://central.sonatype.com/api/v1/publisher
# Send the Authorization header via stdin, keeping the token out of command arguments.
auth="$(printf '%s:%s' "$OSSRH_USERNAME" "$OSSRH_PASSWORD" | base64 -w0)"
request() { printf 'Authorization: Bearer %s\n' "$auth" | curl --silent --show-error --fail-with-body --header @- "$@"; }
deployment="${CENTRAL_DEPLOYMENT_ID:-}"
if [[ -z "$deployment" ]]; then
  deployment="$(request --form bundle=@build/central-bundle.zip "$api/upload?publishingType=AUTOMATIC&name=iroh-kmp-$1")"
fi
[[ "$deployment" =~ ^[a-fA-F0-9-]{36}$ ]] || { echo 'Central returned an invalid deployment ID'; exit 1; }
echo "Central deployment $deployment"
for ((attempt=0; attempt<120; attempt++)); do
  result="$(request --retry 3 -X POST "$api/status?id=$deployment")"
  state="$(jq -er '.deploymentState' <<<"$result")"
  case "$state" in
    PUBLISHED) echo "Published $1"; exit 0 ;;
    FAILED) jq '.errors' <<<"$result"; exit 1 ;;
    *) echo "$state"; sleep 30 ;;
  esac
done
echo "Central is still processing $deployment; use the resume workflow for this deployment." >&2
exit 1
