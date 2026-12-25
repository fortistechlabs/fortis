#!/usr/bin/env bash
# Publish web/ to Cloudflare Pages (project fortis-wallet → https://app.fortistechlabs.com).
# Linux/macOS twin of publish-wallet.ps1. See publish-wallet.md.
#
#   deploy/publish-wallet.sh            production deploy
#   deploy/publish-wallet.sh --preview  throwaway preview with its own URL
#
# Needs web/pkg (wasm) and web/vendor/bitbox-api.bundle.js built first.
# Auth: CLOUDFLARE_API_TOKEN (Account → Cloudflare Pages → Edit). Taken from the
# environment if set, otherwise asked for (not echoed, never stored).
set -euo pipefail

PROJECT=fortis-wallet
# Not a secret: it names the account; the token is what authorises.
ACCOUNT_ID=c322bb8fac729ef05d2f522200d8bdb6
BRANCH=main
[ "${1:-}" = "--preview" ] && BRANCH="preview-$(date +%Y%m%d-%H%M%S)"

cd "$(dirname "$0")/.."
for f in web/pkg/wallet_wasm_bg.wasm web/vendor/bitbox-api.bundle.js; do
    [ -f "$f" ] || { echo "$f is missing — build it first (publish-wallet.md)"; exit 1; }
done
DIRTY=false
[ -n "$(git status --porcelain)" ] && DIRTY=true

TOKEN="${CLOUDFLARE_API_TOKEN:-}"
if [ -z "$TOKEN" ]; then
    read -rs -p "Cloudflare API token: " TOKEN; echo
fi

# Stage a copy so the build manifest is never written into the tracked source.
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
cp -R web/. "$STAGE"
node deploy/build-web-stage.mjs "$STAGE" "$(git rev-parse --short HEAD)" "$(git rev-parse HEAD)" "$DIRTY"

echo "Publishing web/ → $PROJECT ($BRANCH) at $(git rev-parse --short HEAD)"
CLOUDFLARE_ACCOUNT_ID="$ACCOUNT_ID" CLOUDFLARE_API_TOKEN="$TOKEN" \
    npx --yes wrangler@4 pages deploy "$STAGE" \
    --project-name "$PROJECT" --branch "$BRANCH" \
    --commit-hash "$(git rev-parse HEAD)" \
    --commit-message "$(git log -1 --format=%s)" \
    --commit-dirty "$DIRTY"
unset TOKEN
