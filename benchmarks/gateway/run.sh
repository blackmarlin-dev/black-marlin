#!/usr/bin/env bash
# Measures what a Marlin gateway adds: the engines benchmark app called directly, then through a
# gateway on the same machine (ADR 0066). Results go to benchmarks/gateway/results/ as Markdown,
# with the machine and settings.
#
#   benchmarks/gateway/run.sh                          # 30 s per scenario, 64 connections
#   benchmarks/gateway/run.sh --duration 60s --connections 256
#   benchmarks/gateway/run.sh --smoke                  # checks the harness without load; no oha needed
#   benchmarks/gateway/run.sh --force                  # record even if the machine check fails (marked forced)
#
# The upstream and the gateway share the machine, so a run shows the gateway's added latency and
# cost per request, not a production layout. Load comes from oha (brew install oha).
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
here="$root/benchmarks/gateway"
duration=30s
warmup=10s
connections=64
smoke=false
force=false
upstream_port=18481
gateway_port=18482

while [ $# -gt 0 ]; do
  case "$1" in
    --duration) duration="$2"; shift 2 ;;
    --warmup) warmup="$2"; shift 2 ;;
    --connections) connections="$2"; shift 2 ;;
    --smoke) smoke=true; shift ;;
    --force) force=true; shift ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "error: unknown option $1. See $0 --help." >&2; exit 1 ;;
  esac
done

if ! $smoke && ! command -v oha >/dev/null; then
  echo "error: oha isn't installed. Install it with 'brew install oha' or 'cargo install oha'," >&2
  echo "       or run '$0 --smoke' to check the harness without load." >&2
  exit 1
fi

order_body='{"customer":"acme","lines":[{"sku":"A-1","quantity":2},{"sku":"B-7","quantity":1}]}'
# name | method | path | expected status
scenarios="plaintext|GET|/plaintext|200
json|GET|/json|200
post-json|POST|/orders|201
io-10ms|GET|/io|200"

echo "==> Building the upstream and the gateway"
(cd "$root" && ./gradlew --quiet :benchmarks:engines:installDist :benchmarks:gateway:installDist)
mkdir -p "$here/build"

# shellcheck source=../guard.sh
guard_force=$force
guard_skip=$smoke
. "$root/benchmarks/guard.sh"
guard_check

stamp="$(date +%Y-%m-%d-%H%M)"
mkdir -p "$here/results"

pids=()
stop_apps() {
  for pid in ${pids[@]+"${pids[@]}"}; do
    if kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid"
      wait "$pid" 2>/dev/null || true
    fi
  done
}
trap stop_apps EXIT

wait_for() {
  until curl -sf -o /dev/null "$1"; do
    kill -0 "$2" 2>/dev/null || { echo "error: $3 exited; see $here/build/$3.log" >&2; exit 1; }
    sleep 0.02
  done
}

echo "==> Starting the upstream on $upstream_port and the gateway on $gateway_port"
JAVA_OPTS="-Xms256m -Xmx512m" "$root/benchmarks/engines/build/install/engines/bin/engines" \
  --marlin.server.port="$upstream_port" --marlin.server.host=127.0.0.1 --marlin.log.level=warn \
  >"$here/build/upstream.log" 2>&1 &
pids+=($!)
wait_for "http://127.0.0.1:$upstream_port/json" "${pids[0]}" upstream
JAVA_OPTS="-Xms256m -Xmx512m" "$here/build/install/gateway/bin/gateway" \
  --marlin.server.port="$gateway_port" --marlin.server.host=127.0.0.1 --marlin.log.level=warn \
  --marlin.gateway.routes.all.path=/** --marlin.gateway.routes.all.access=public \
  --marlin.gateway.routes.all.to="http://127.0.0.1:$upstream_port" \
  >"$here/build/gateway.log" 2>&1 &
pids+=($!)
wait_for "http://127.0.0.1:$gateway_port/json" "${pids[1]}" gateway

# oha 1.x writes JSON with --output-format json; older releases use -j.
oha_json() {
  if oha --help 2>/dev/null | grep -q -- '--output-format'; then
    oha --no-tui --output-format json "$@"
  else
    oha --no-tui -j "$@"
  fi
}

rows=""
while IFS='|' read -r name method path status; do
  for via in direct gateway; do
    port=$([ "$via" = direct ] && echo "$upstream_port" || echo "$gateway_port")
    url="http://127.0.0.1:$port$path"
    if [ "$method" = POST ]; then
      args=(-m POST -H "Content-Type: application/json" -d "$order_body")
      got=$(curl -s -o "$here/build/$via-$name.body" -w '%{http_code}' -X POST -H "Content-Type: application/json" \
        -d "$order_body" "$url")
    else
      args=()
      got=$(curl -s -o "$here/build/$via-$name.body" -w '%{http_code}' "$url")
    fi
    [ "$got" = "$status" ] || { echo "error: $via $method $path answered $got, expected $status" >&2; exit 1; }
    $smoke && continue

    echo "    $name $via: warm-up $warmup, then $duration"
    oha --no-tui -z "$warmup" -c "$connections" ${args[@]+"${args[@]}"} "$url" >/dev/null
    oha_json -z "$duration" -c "$connections" ${args[@]+"${args[@]}"} "$url" >"$here/build/$via-$name.json"
    rows+="$(python3 - "$here/build/$via-$name.json" "$name" "$via" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
s, p = data["summary"], data.get("latencyPercentiles", {})
ms = lambda key: f"{p[key] * 1000:.2f}" if p.get(key) is not None else "-"
print(f"| {sys.argv[2]} | {sys.argv[3]} | {s['requestsPerSec']:,.0f} | {ms('p50')} | {ms('p99')} | {s['successRate'] * 100:.2f}% |")
PY
)"$'\n'
  done
  if ! cmp -s "$here/build/direct-$name.body" "$here/build/gateway-$name.body" && [ "$name" != post-json ]; then
    echo "error: $path answered differently through the gateway; compare $here/build/*-$name.body" >&2
    exit 1
  fi
done <<<"$scenarios"

gateway_rss=$(( $(ps -o rss= -p "${pids[1]}") / 1024 ))
guard_after
report="$here/results/$stamp$(if $smoke; then echo -smoke; fi).md"
{
  echo "# Gateway benchmark, $stamp"
  echo
  guard_banner
  echo "| Setting | Value |"
  echo "| --- | --- |"
  guard_rows
  echo "| Layout | upstream (benchmarks/engines app, Helidon) and gateway (Helidon) on the same machine |"
  if $smoke; then
    echo "| Mode | smoke: each scenario checked once directly and through the gateway, no load |"
  else
    echo "| Load | $(oha --version 2>/dev/null | head -1), $connections connections, $duration per scenario after $warmup warm-up |"
  fi
  echo "| Gateway RSS at the end (MB) | $gateway_rss |"
  echo
  if ! $smoke; then
    echo "## Direct and through the gateway"
    echo
    echo "| Scenario | Path | Requests/s | p50 (ms) | p99 (ms) | Success |"
    echo "| --- | --- | --- | --- | --- | --- |"
    printf '%s' "$rows"
  fi
} > "$report"

echo
cat "$report"
echo
echo "Saved $report"
