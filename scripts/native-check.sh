#!/usr/bin/env bash
# Builds Black Marlin apps as native images and checks they answer like the JVM build (ADR 0046,
# phase 3): the hello-modules example, and an app made with `marlin new`, `marlin g res` and
# `marlin add native`. CI runs this; locally it needs GraalVM for JDK 25 in GRAALVM_HOME:
#
#   GRAALVM_HOME=~/.sdkman/candidates/java/25.0.1-graalce scripts/native-check.sh
#   scripts/native-check.sh /tmp/native   # a work directory you choose (must not exist)
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
work="${1:-$(mktemp -d)/marlin-native}"
if [[ -e "$work" ]]; then
  echo "error: $work already exists. Pass a path that doesn't exist yet." >&2
  exit 1
fi
mkdir -p "$work"
port="${NATIVE_CHECK_PORT:-8095}"
if [ -z "${GRAALVM_HOME:-}" ] && [ ! -x "${JAVA_HOME:-/nonexistent}/bin/native-image" ]; then
  echo "error: native-image wasn't found. Set GRAALVM_HOME to a GraalVM for JDK 25." >&2
  exit 1
fi
if curl -s -o /dev/null "http://127.0.0.1:$port/"; then
  echo "error: something already answers on port $port. Stop it, or set NATIVE_CHECK_PORT." >&2
  exit 1
fi

step() { printf '\n==> %s\n' "$*"; }
fail() { echo "error: $*" >&2; [ -f "$work/app.log" ] && tail -20 "$work/app.log" >&2; exit 1; }

pid=""
trap '[ -n "$pid" ] && kill "$pid" 2>/dev/null || true' EXIT

# start <dir> <binary> [args...]: runs the binary from its project folder (where .env and ./config are).
start() {
  local dir="$1"; shift
  (cd "$dir" && exec "$@" --marlin.server.port="$port") > "$work/app.log" 2>&1 &
  pid=$!
  for _ in $(seq 1 100); do
    curl -sf -o /dev/null "http://127.0.0.1:$port/health/live" && return 0
    kill -0 "$pid" 2>/dev/null || fail "the native app exited before answering"
    sleep 0.1
  done
  fail "the native app didn't answer /health/live in 10 s"
}
stop() {
  kill -TERM "$pid"
  wait "$pid" || true
  pid=""
  grep -q "Stopped in" "$work/app.log" || fail "the native app didn't shut down gracefully"
}
# expect <status> <method> <path> [body] [grep pattern]
expect() {
  local status="$1" method="$2" path="$3" body="${4:-}" pattern="${5:-}" got
  if [ -n "$body" ]; then
    got=$(curl -s -o "$work/body" -w '%{http_code}' -X "$method" -H 'content-type: application/json' -d "$body" \
      "http://127.0.0.1:$port$path")
  else
    got=$(curl -s -o "$work/body" -w '%{http_code}' -X "$method" "http://127.0.0.1:$port$path")
  fi
  [ "$got" = "$status" ] || fail "$method $path answered $got, not $status: $(head -c 300 "$work/body")"
  if [ -n "$pattern" ]; then
    grep -q -- "$pattern" "$work/body" || fail "$method $path didn't return $pattern: $(head -c 300 "$work/body")"
  fi
  if grep -q "ERROR" "$work/app.log"; then
    fail "$method $path logged an error"
  fi
}

step "hello-modules as a native image"
(cd "$repo" && ./gradlew --quiet :examples:hello-modules:nativeCompile)
start "$repo/examples/hello-modules" "$repo/examples/hello-modules/build/native/nativeCompile/hello-modules"
expect 200 GET /api/users "" '"name":"Ada Lovelace"'
expect 400 GET "/api/users?email=bad" "" "must be a valid email address"
expect 404 GET /api/users/00000000-0000-0000-0000-000000000000
expect 401 POST /api/users '{"name":"A","email":"a@b.co"}' "X-Api-Key"
stop

step "Publishing the framework to Maven Local and building the CLI"
(cd "$repo" && ./gradlew --quiet publishToMavenLocal)
(cd "$repo/cli" && cargo build --quiet --release)
marlin="$repo/cli/target/release/marlin"
export MARLIN_MAVEN_LOCAL=1
export MARLIN_CONFIG_HOME="$work/.marlin-config"
unset MARLIN_PACKAGE_PREFIX
if ! git config user.email >/dev/null; then
  export GIT_AUTHOR_NAME="Marlin E2E" GIT_AUTHOR_EMAIL="e2e@localhost"
  export GIT_COMMITTER_NAME="$GIT_AUTHOR_NAME" GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
fi

step "A generated app as a native image: marlin new, g res, add native, build --native"
(cd "$work" && "$marlin" new shop >/dev/null)
app="$work/shop"
(cd "$app" && "$marlin" g res product >/dev/null && git add -A && git commit -qm "products" \
  && "$marlin" add native >/dev/null && "$marlin" build --native >/dev/null)
binary="$app/build/native/nativeCompile/shop"
[ -x "$binary" ] || fail "marlin build --native didn't write $binary"
grep -q '"type": "com.example.shop.product.dto.CreateProductRequest"' \
  "$app"/build/classes/java/main/META-INF/native-image/marlin/*/reachability-metadata.json \
  || fail "the processor didn't register the request record for native JSON"

start "$app" "$binary"
expect 201 POST /product '{"name":"Lamp"}' '"name":"Lamp"'
id=$(sed -E 's/.*"id":"([^"]+)".*/\1/' "$work/body")
expect 200 GET "/product/$id" "" '"createdAt":'
expect 200 GET /product "" '"name":"Lamp"'
expect 400 POST /product '{"name":""}' "must not be blank"
expect 400 POST /product '{"name":' "Malformed JSON"
expect 404 GET /openapi.json
stop

start "$app" "$binary" --profile=dev
expect 200 GET /openapi.json "" '"openapi"'
expect 200 GET /docs/swagger-ui-bundle.js
expect 200 GET /_marlin/api/routes "" '"/product"'
stop

printf '\n==> OK: hello-modules and a generated app run as native images (%s)\n' "$work"
