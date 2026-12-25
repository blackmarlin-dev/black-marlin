#!/usr/bin/env bash
# Runs the same Marlin app on each HTTP engine and measures startup, memory, throughput and
# latency. Results go to benchmarks/engines/results/ as Markdown, with the machine and settings.
#
#   benchmarks/engines/run.sh                       # every engine, 30 s per scenario, 64 connections
#   benchmarks/engines/run.sh --duration 60s --connections 256 --engines helidon
#   benchmarks/engines/run.sh --smoke               # checks the harness without load; no oha needed
#   benchmarks/engines/run.sh --force               # record even if the machine check fails (marked forced)
#
# Load comes from oha (https://github.com/hatoo/oha): brew install oha, or cargo install oha.
# Laptop numbers are for comparing engines on one machine; publish only runs on documented
# hardware with nothing else running (benchmarks/README.md).
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
here="$root/benchmarks/engines"
duration=30s
warmup=10s
connections=64
engines="helidon jdk"
smoke=false
force=false
port=18480

while [ $# -gt 0 ]; do
  case "$1" in
    --duration) duration="$2"; shift 2 ;;
    --warmup) warmup="$2"; shift 2 ;;
    --connections) connections="$2"; shift 2 ;;
    --engines) engines="$2"; shift 2 ;;
    --port) port="$2"; shift 2 ;;
    --smoke) smoke=true; shift ;;
    --force) force=true; shift ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "error: unknown option $1. See $0 --help." >&2; exit 1 ;;
  esac
done

if ! $smoke && ! command -v oha >/dev/null; then
  echo "error: oha isn't installed. Install it with 'brew install oha' or 'cargo install oha'," >&2
  echo "       or run '$0 --smoke' to check the harness without load." >&2
  exit 1
fi

now_ms() { python3 -c 'import time; print(int(time.time() * 1000))'; }

order_body='{"customer":"acme","lines":[{"sku":"A-1","quantity":2},{"sku":"B-7","quantity":1}]}'
order_id=7f8c3a52-1b2e-4c4d-9a6e-2f1d0b9c8e01
# name | method | path | expected status
scenarios="plaintext|GET|/plaintext|200
json|GET|/json|200
path-param|GET|/orders/$order_id|200
post-json|POST|/orders|201
io-10ms|GET|/io|200"

echo "==> Building the benchmark app"
(cd "$root" && ./gradlew --quiet :benchmarks:engines:installDist)
app="$here/build/install/engines/bin/engines"

# shellcheck source=../guard.sh
guard_force=$force
guard_skip=$smoke
. "$root/benchmarks/guard.sh"
guard_check

stamp="$(date +%Y-%m-%d-%H%M)"
mkdir -p "$here/results"

pid=""
stop_app() {
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    kill -TERM "$pid"
    wait "$pid" 2>/dev/null || true
  fi
  pid=""
}
trap stop_app EXIT

# oha 1.x writes JSON with --output-format json; older releases use -j.
oha_json() {
  if oha --help 2>/dev/null | grep -q -- '--output-format'; then
    oha --no-tui --output-format json "$@"
  else
    oha --no-tui -j "$@"
  fi
}

startup_rows=""
load_rows=""
for engine in $engines; do
  echo "==> $engine"
  start=$(now_ms)
  JAVA_OPTS="-Xms256m -Xmx512m" "$app" --marlin.server.engine="$engine" --marlin.server.port="$port" \
    --marlin.server.host=127.0.0.1 --marlin.log.level=warn >"$here/build/$engine.log" 2>&1 &
  pid=$!
  until curl -sf -o /dev/null "http://127.0.0.1:$port/json"; do
    kill -0 "$pid" 2>/dev/null || { echo "error: the app exited; see $here/build/$engine.log" >&2; exit 1; }
    sleep 0.02
  done
  first_response=$(( $(now_ms) - start ))
  idle_rss=$(( $(ps -o rss= -p "$pid") / 1024 ))

  while IFS='|' read -r name method path status; do
    url="http://127.0.0.1:$port$path"
    if [ "$method" = POST ]; then
      args=(-m POST -H "Content-Type: application/json" -d "$order_body")
      got=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "Content-Type: application/json" -d "$order_body" "$url")
    else
      args=()
      got=$(curl -s -o /dev/null -w '%{http_code}' "$url")
    fi
    [ "$got" = "$status" ] || { echo "error: $engine $method $path answered $got, expected $status" >&2; exit 1; }
    $smoke && continue

    echo "    $name: warm-up $warmup, then $duration"
    oha --no-tui -z "$warmup" -c "$connections" ${args[@]+"${args[@]}"} "$url" >/dev/null
    oha_json -z "$duration" -c "$connections" ${args[@]+"${args[@]}"} "$url" >"$here/build/$engine-$name.json"
    load_rows+="$(python3 - "$here/build/$engine-$name.json" "$engine" "$name" <<'EOF'
import json, sys
data = json.load(open(sys.argv[1]))
s, p = data["summary"], data.get("latencyPercentiles", {})
ms = lambda key: f"{p[key] * 1000:.2f}" if p.get(key) is not None else "-"
print(f"| {sys.argv[2]} | {sys.argv[3]} | {s['requestsPerSec']:,.0f} | {ms('p50')} | {ms('p99')} | {s['successRate'] * 100:.2f}% |")
EOF
)"$'\n'
  done <<<"$scenarios"

  loaded_rss=$(( $(ps -o rss= -p "$pid") / 1024 ))
  startup_rows+="| $engine | $first_response | $idle_rss | $($smoke && echo - || echo "$loaded_rss") |"$'\n'
  stop_app
done

guard_after
report="$here/results/$stamp$(if $smoke; then echo -smoke; fi).md"
{
  echo "# Engine benchmark, $stamp"
  echo
  guard_banner
  echo "| Setting | Value |"
  echo "| --- | --- |"
  guard_rows
  if $smoke; then
    echo "| Mode | smoke: endpoints checked once, no load |"
  else
    echo "| Load | $(oha --version 2>/dev/null | head -1), $connections connections, $duration per scenario after $warmup warm-up |"
  fi
  echo
} > "$report"
{
  echo "## Startup and memory"
  echo
  echo "Time from launching the JVM to the first 200 response, and resident memory."
  echo
  echo "| Engine | First response (ms) | Idle RSS (MB) | RSS after load (MB) |"
  echo "| --- | --- | --- | --- |"
  printf '%s' "$startup_rows"
  if ! $smoke; then
    echo
    echo "## Throughput and latency"
    echo
    echo "| Engine | Scenario | Requests/s | p50 (ms) | p99 (ms) | Success |"
    echo "| --- | --- | --- | --- | --- | --- |"
    printf '%s' "$load_rows"
  fi
} >>"$report"

echo
cat "$report"
echo
echo "Saved $report"
