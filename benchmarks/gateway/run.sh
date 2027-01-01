#!/usr/bin/env bash
# Measures what a gateway adds: the engines benchmark app called directly, then through each
# gateway on the same machine, one at a time: marlin-gateway (ADR 0066) and Spring Cloud Gateway
# on WebFlux and on Web MVC (ADR 0088). Results go to benchmarks/gateway/results/ as Markdown,
# with the machine and settings.
#
#   benchmarks/gateway/run.sh                          # every gateway, 30 s per scenario, 64 connections
#   benchmarks/gateway/run.sh --gateways "marlin spring-webflux" --duration 60s --connections 256
#   benchmarks/gateway/run.sh --smoke                  # checks every gateway's answers without load; no oha needed
#   benchmarks/gateway/run.sh --force                  # record even if the machine check fails (marked forced)
#   benchmarks/gateway/run.sh --cool 900               # wait up to 900 s for full CPU speed before each gateway
#
# The upstream and the gateway share the machine, so a run shows each gateway's added latency and
# cost per request, not a production layout. Load comes from oha (brew install oha).
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
here="$root/benchmarks/gateway"
all="marlin spring-webflux spring-webmvc"
gateways="$all"
duration=30s
warmup=10s
connections=64
smoke=false
force=false
cool=600
upstream_port=18481
gateway_port=18482
jvm_opts="-Xms256m -Xmx512m -XX:+UseCompactObjectHeaders"

while [ $# -gt 0 ]; do
  case "$1" in
    --gateways) gateways="$2"; shift 2 ;;
    --duration) duration="$2"; shift 2 ;;
    --warmup) warmup="$2"; shift 2 ;;
    --connections) connections="$2"; shift 2 ;;
    --smoke) smoke=true; shift ;;
    --force) force=true; shift ;;
    --cool) cool="$2"; shift 2 ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "error: unknown option $1. See $0 --help." >&2; exit 1 ;;
  esac
done

for g in $gateways; do
  case " $all " in *" $g "*) ;; *) echo "error: unknown gateway '$g'. Pick from: $all." >&2; exit 1 ;; esac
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

echo "==> Building the upstream and the gateways"
(cd "$root" && ./gradlew --quiet :benchmarks:engines:installDist :benchmarks:gateway:installDist)
case " $gateways " in *" spring-"*)
  (cd "$root" && ./gradlew --quiet -p benchmarks/gateway/spring-cloud-gateway bootJar) ;;
esac
mkdir -p "$here/build"

# shellcheck source=../guard.sh
guard_force=$force
guard_skip=$smoke
guard_cool=$cool
. "$root/benchmarks/guard.sh"
guard_check

stamp="$(date +%Y-%m-%d-%H%M)"
mkdir -p "$here/results"

upstream=""
pid=""
stop_pid() {
  if [ -n "$1" ] && kill -0 "$1" 2>/dev/null; then
    kill -TERM "$1"
    wait "$1" 2>/dev/null || true
  fi
}
cleanup() {
  stop_pid "$pid"
  stop_pid "$upstream"
}
trap cleanup EXIT

# Shows why an app failed: the log's errors first, since a stack trace's root cause is often
# above its last 40 lines, then the end of the log.
show_log() {
  echo "Errors in $1:" >&2
  { grep -E "Caused by|FATAL|ERROR|Error:" "$1" || true; } | head -n 12 >&2
  echo "The end of $1:" >&2
  tail -n 40 "$1" >&2
}
# Waits for $1 to answer. A process that exits, or doesn't answer in 120 s, ends the run with its
# log, since CI keeps no build folder.
wait_for() {
  local deadline=$((SECONDS + 120))
  until curl -sf -o /dev/null "$1"; do
    if ! kill -0 "$2" 2>/dev/null; then
      echo "error: $3 exited before answering." >&2
      show_log "$here/build/$3.log"
      exit 1
    fi
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "error: $3 didn't answer $1 within 120 s." >&2
      show_log "$here/build/$3.log"
      exit 1
    fi
    sleep 0.02
  done
}

cpu_seconds() {
  ps -o time= -p "$1" 2>/dev/null | python3 -c '
import sys
total = 0.0
for line in sys.stdin:
    value = 0.0
    for part in line.strip().split(":"):
        value = value * 60 + float(part)
    total += value
print(f"{total:.2f}")'
}

start_gateway() {
  local log="$here/build/$1.log"
  case "$1" in
    marlin) JAVA_OPTS="$jvm_opts" "$here/build/install/gateway/bin/gateway" \
      --marlin.server.port="$gateway_port" --marlin.server.host=127.0.0.1 --marlin.log.level=warn \
      --marlin.gateway.routes.all.path=/** --marlin.gateway.routes.all.access=public \
      --marlin.gateway.routes.all.to="http://127.0.0.1:$upstream_port" >"$log" 2>&1 & ;;
    spring-webflux|spring-webmvc)
      PORT="$gateway_port" UPSTREAM="http://127.0.0.1:$upstream_port" \
        java $jvm_opts -jar "$here/spring-cloud-gateway/${1#spring-}/build/libs/app.jar" >"$log" 2>&1 & ;;
  esac
  pid=$!
}

gateway_version() {
  case "$1" in
    marlin) echo "marlin-gateway $(sed -n 's/^version=//p' "$root/gradle.properties") on Helidon $(sed -n 's/^helidon = "\(.*\)"/\1/p' "$root/gradle/libs.versions.toml")" ;;
    spring-webflux) echo "Spring Cloud Gateway $(spring_cloud) (gateway-server-webflux), Spring Boot $(spring_boot), Netty" ;;
    spring-webmvc) echo "Spring Cloud Gateway $(spring_cloud) (gateway-server-webmvc), Spring Boot $(spring_boot), Tomcat, virtual threads" ;;
  esac
}
spring_cloud() { sed -n 's/.*spring-cloud-dependencies:\([^"]*\)".*/\1/p' "$here/spring-cloud-gateway/build.gradle.kts"; }
spring_boot() { sed -n 's/.*springframework.boot") version "\([^"]*\)".*/\1/p' "$here/spring-cloud-gateway/build.gradle.kts"; }

# oha 1.x writes JSON with --output-format json; older releases use -j.
oha_json() {
  if oha --help 2>/dev/null | grep -q -- '--output-format'; then
    oha --no-tui --output-format json "$@"
  else
    oha --no-tui -j "$@"
  fi
}

# Measures every scenario on port $1 for the row label $2, with CPU counted for process $3.
rows=""
measure() {
  local port="$1" via="$2" proc="$3" name method path status url args got before after
  while IFS='|' read -r name method path status; do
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
    # Each gateway must pass on what the upstream answers; a POST's body holds a new id.
    if [ "$via" != direct ] && [ "$name" != post-json ] && ! cmp -s "$here/build/direct-$name.body" "$here/build/$via-$name.body"; then
      echo "error: $path answered differently through $via; compare $here/build/*-$name.body" >&2
      exit 1
    fi
    $smoke && continue

    echo "    $name $via: warm-up $warmup, then $duration"
    oha --no-tui -z "$warmup" -c "$connections" ${args[@]+"${args[@]}"} "$url" >/dev/null
    before=$(cpu_seconds "$proc")
    oha_json -z "$duration" -c "$connections" ${args[@]+"${args[@]}"} "$url" >"$here/build/$via-$name.json"
    after=$(cpu_seconds "$proc")
    rows+="$(python3 - "$here/build/$via-$name.json" "$name" "$via" "$status" "$before" "$after" <<'PY'
import json, sys
path, name, via, expected, before, after = sys.argv[1:]
data = json.load(open(path))
s, p = data["summary"], data.get("latencyPercentiles", {})
codes = {str(k): v for k, v in data.get("statusCodeDistribution", {}).items()}
ok = codes.get(expected, 0)
rps = ok / s["total"] if s.get("total") else 0
cpu = float(after) - float(before)
ms = lambda key: f"{p[key] * 1000:.2f}" if p.get(key) is not None else "-"
per_cpu = f"{ok / cpu:,.0f}" if cpu > 0 else "-"
print(f"| {name} | {via} | {rps:,.0f} | {ms('p50')} | {ms('p99')} | {per_cpu} | {s['successRate'] * 100:.2f}% |")
PY
)"$'\n'
  done <<<"$scenarios"
}

echo "==> Starting the upstream on $upstream_port"
JAVA_OPTS="$jvm_opts" "$root/benchmarks/engines/build/install/engines/bin/engines" \
  --marlin.server.port="$upstream_port" --marlin.server.host=127.0.0.1 --marlin.log.level=warn \
  >"$here/build/upstream.log" 2>&1 &
upstream=$!
wait_for "http://127.0.0.1:$upstream_port/json" "$upstream" upstream
guard_settle direct
measure "$upstream_port" direct "$upstream"
$smoke || guard_part_end direct
machine_rows="| direct | $guard_part_status |"$'\n'

versions=""
for g in $gateways; do
  echo "==> $g on $gateway_port"
  guard_settle "$g"
  start_gateway "$g"
  wait_for "http://127.0.0.1:$gateway_port/json" "$pid" "$g"
  measure "$gateway_port" "$g" "$pid"
  $smoke || guard_part_end "$g"
  machine_rows+="| $g | $guard_part_status |"$'\n'
  rss=$(( $(ps -o rss= -p "$pid") / 1024 ))
  versions+="| $g | $(gateway_version "$g") | $rss |"$'\n'
  stop_pid "$pid"
  pid=""
done

guard_after
report="$here/results/$stamp$(if $smoke; then echo -smoke; fi).md"
{
  echo "# Gateway benchmark, $stamp"
  echo
  guard_banner
  echo "| Setting | Value |"
  echo "| --- | --- |"
  guard_rows
  echo "| JVM options | \`$jvm_opts\`, for the upstream and every gateway |"
  echo "| Layout | upstream (benchmarks/engines app, Helidon) and one gateway at a time, on the same machine |"
  if $smoke; then
    echo "| Mode | smoke: each scenario checked once directly and through each gateway, no load |"
  else
    echo "| Load | $(oha --version 2>/dev/null | head -1), $connections connections, $duration per scenario after $warmup warm-up |"
  fi
  echo
  echo "| Gateway | Stack | RSS at the end (MB) |"
  echo "| --- | --- | --- |"
  printf '%s' "$versions"
  echo
  if ! $smoke; then
    echo "## Machine per part"
    echo
    echo "Before each part the run waits up to ${cool} s for the CPU to come back to full speed. Compare"
    echo "only parts at full speed throughout."
    echo
    echo "| Part | Machine |"
    echo "| --- | --- |"
    printf '%s' "$machine_rows"
    echo
    echo "## Direct and through each gateway"
    echo
    echo "Requests per CPU-second divides the requests answered by the CPU time of the process measured:"
    echo "the upstream for direct, the gateway otherwise (the upstream's own CPU isn't counted)."
    echo
    echo "| Scenario | Via | Requests/s | p50 (ms) | p99 (ms) | Requests per CPU-s | Success |"
    echo "| --- | --- | --- | --- | --- | --- | --- |"
    printf '%s' "$rows" | sort -s -t'|' -k2,2
  fi
} > "$report"

echo
cat "$report"
echo
echo "Saved $report"
