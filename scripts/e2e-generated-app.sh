#!/usr/bin/env bash
# End-to-end check of what a new user does: publish the framework locally, create apps with the
# CLI, generate a resource and run the generated tests. CI runs this; run it locally the same way:
#
#   scripts/e2e-generated-app.sh            # uses a fresh temporary directory
#   scripts/e2e-generated-app.sh /tmp/e2e   # or a directory you choose (must not exist)
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
work="${1:-$(mktemp -d)/marlin-e2e}"
if [[ -e "$work" ]]; then
  echo "error: $work already exists. Pass a path that doesn't exist yet." >&2
  exit 1
fi
mkdir -p "$work"

step() { printf '\n==> %s\n' "$*"; }

step "Publishing the framework to Maven Local"
(cd "$repo" && ./gradlew --quiet publishToMavenLocal)

step "Building the CLI"
(cd "$repo/cli" && cargo build --quiet --release)
marlin="$repo/cli/target/release/marlin"

# marlin new commits the scaffold; CI runners have no git identity, so give them one.
if ! git config user.email >/dev/null; then
  export GIT_AUTHOR_NAME="Marlin E2E" GIT_AUTHOR_EMAIL="e2e@localhost"
  export GIT_COMMITTER_NAME="$GIT_AUTHOR_NAME" GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
fi

# One app per architecture (marlin new --arch); each gets a resource plus single generators, so
# every layout's folders, imports and module registration compile and pass their tests.
for arch in layer feature hexagonal modular; do
  step "marlin new shop-$arch --arch $arch, then marlin g res payments, s refunds, enum payment-status"
  cd "$work"
  "$marlin" new "shop-$arch" --arch "$arch" >/dev/null
  cd "shop-$arch"
  "$marlin" g res payments
  "$marlin" g s refunds -p payments --force
  "$marlin" g enum payment-status -p payments --force
  "$marlin" doctor

  step "Building and testing shop-$arch"
  ./gradlew --quiet build
  "$marlin" routes | tee routes.txt
  for route in "GET /payments" "POST /payments" "DELETE /payments/{id}"; do
    read -r method path <<<"$route"
    grep -qE "^${method} +${path//\{/\\{}( |\$)" routes.txt \
      || { echo "error: route '$route' missing from marlin routes in shop-$arch" >&2; exit 1; }
  done
done

step "marlin new with postgres, security and ai features, and JSON logs"
cd "$work"
"$marlin" new agent-api --db postgres --features security,ai --log-format json >/dev/null
grep -q "format: json" agent-api/src/main/resources/application.yml \
  || { echo "error: --log-format json wasn't written to application.yml" >&2; exit 1; }
(cd agent-api && ./gradlew --quiet build)

step "OK: generated apps build and pass their tests ($work)"
