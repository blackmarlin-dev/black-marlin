#!/usr/bin/env bash
# Runs the same five routes on Marlin, Spring Boot, Quarkus, NestJS and FastAPI, one at a time on
# this machine, and measures startup, memory, throughput, latency and CPU cost. Every app reads the
# same Postgres, which runs in Docker. Results go to benchmarks/frameworks/results/ as Markdown.
#
#   benchmarks/frameworks/run.sh                          # every app, 20 s per scenario, 64 connections
#   benchmarks/frameworks/run.sh --frameworks "marlin quarkus" --duration 60s --connections "16 256"
#   benchmarks/frameworks/run.sh --workers 4              # Node and Python processes (default: physical cores)
#   benchmarks/frameworks/run.sh --skip-build             # reuse the last build of each app
#   benchmarks/frameworks/run.sh --smoke                  # builds, starts and checks every app; no load
#   benchmarks/frameworks/run.sh --force                  # record even if the machine check fails (marked forced)
#   benchmarks/frameworks/run.sh --cool 900               # wait up to 900 s for full CPU speed before each app (default 600)
#
# Needs a JDK 25, Node 20+, Python 3.10+, Docker and oha (brew install oha); marlin-native also
# needs GRAALVM_HOME set to a GraalVM for JDK 25. Laptop numbers compare frameworks on one
# machine; publish only runs on documented hardware (benchmarks/README.md).
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
here="$root/benchmarks/frameworks"
all="marlin marlin-aot marlin-native spring-boot quarkus nestjs nestjs-fastify fastapi"
frameworks="$all"
duration=20s
warmup=5s
connections="64"
workers="$(sysctl -n hw.physicalcpu 2>/dev/null || nproc)"
starts=3
pool=16
port=18490
build=true
smoke=false
force=false
cool=600
image="postgres:17-alpine"
jvm_opts="-Xmx512m -XX:+UseCompactObjectHeaders"

while [ $# -gt 0 ]; do
  case "$1" in
    --frameworks) frameworks="$2"; shift 2 ;;
    --duration) duration="$2"; shift 2 ;;
    --warmup) warmup="$2"; shift 2 ;;
    --connections) connections="$2"; shift 2 ;;
    --workers) workers="$2"; shift 2 ;;
    --starts) starts="$2"; shift 2 ;;
    --pool) pool="$2"; shift 2 ;;
    --port) port="$2"; shift 2 ;;
    --skip-build) build=false; shift ;;
    --smoke) smoke=true; starts=1; shift ;;
    --force) force=true; shift ;;
    --cool) cool="$2"; shift 2 ;;
    -h|--help) sed -n '2,16p' "$0"; exit 0 ;;
    *) echo "error: unknown option $1. See $0 --help." >&2; exit 1 ;;
  esac
done

for f in $frameworks; do
  case " $all " in *" $f "*) ;; *) echo "error: unknown framework '$f'. Pick from: $all." >&2; exit 1 ;; esac
done
need() { command -v "$1" >/dev/null || { echo "error: $1 isn't installed. $2" >&2; exit 1; }; }
need java "Install a JDK 25 (sdk install java 25-tem)."
need node "Install Node 20 or later (nvm install --lts)."
need python3 "Install Python 3.10 or later."
need docker "Install Docker; the benchmark runs its own Postgres container."
$smoke || need oha "Install it with 'brew install oha' or 'cargo install oha', or run '$0 --smoke'."
docker info >/dev/null 2>&1 || { echo "error: Docker isn't running. Start it and run $0 again." >&2; exit 1; }
if curl -s -o /dev/null "http://127.0.0.1:$port/"; then
  echo "error: something already answers on port $port. Stop it, or pick another with --port." >&2
  exit 1
fi

now_ms() { python3 -c 'import time; print(int(time.time() * 1000))'; }

# ---------------------------------------------------------------------------------------------
# The apps: how each one is built, started and sized.

build_app() {
  case "$1" in
    marlin) (cd "$root" && ./gradlew --quiet :benchmarks:frameworks-marlin:installDist) ;;
    marlin-aot)
      # The same app with Java's AOT cache, trained the way the generated Dockerfile trains it
      # (ADR 0046, phase 3). The JVM options must match the ones it starts with.
      build_app marlin
      rm -f "$here/build/marlin.aot"
      JAVA_OPTS="$jvm_opts -XX:AOTCacheOutput=$here/build/marlin.aot" \
        "$here/marlin/build/install/frameworks-marlin/bin/frameworks-marlin" --marlin.aot.train=true \
        >"$here/build/marlin-aot-train.log" 2>&1
      [ -f "$here/build/marlin.aot" ] || { echo "error: training wrote no AOT cache; see $here/build/marlin-aot-train.log." >&2; exit 1; } ;;
    marlin-native)
      # The same app as a native image (ADR 0046, phase 3), built with GraalVM's native-image.
      [ -n "${GRAALVM_HOME:-}" ] || { echo "error: marlin-native needs GRAALVM_HOME set to a GraalVM for JDK 25." >&2; exit 1; }
      (cd "$root" && ./gradlew --quiet :benchmarks:frameworks-marlin:nativeCompile) ;;
    spring-boot) (cd "$root" && ./gradlew --quiet -p benchmarks/frameworks/spring-boot bootJar) ;;
    quarkus) (cd "$here/quarkus" && ./mvnw -q -B package -DskipTests) ;;
    nestjs|nestjs-fastify)
      cd "$here/nestjs"
      if [ ! -f node_modules/.package-lock.json ] || [ package-lock.json -nt node_modules/.package-lock.json ]; then
        npm ci --no-audit --no-fund --loglevel=error
      fi
      npm run -s build
      cd "$root" ;;
    fastapi)
      cd "$here/fastapi"
      if [ ! -f .venv/installed ] || [ requirements.txt -nt .venv/installed ]; then
        python3 -m venv .venv
        .venv/bin/pip install -q --disable-pip-version-check -r requirements.txt
        touch .venv/installed
      fi
      cd "$root" ;;
  esac
}

# Starts the app in the background and sets $pid.
start_app() {
  local log="$here/build/$1.log"
  export PORT="$port" DB_HOST=127.0.0.1 DB_PORT="$db_port" DB_POOL="$pool"
  case "$1" in
    marlin) JAVA_OPTS="$jvm_opts" "$here/marlin/build/install/frameworks-marlin/bin/frameworks-marlin" >"$log" 2>&1 & ;;
    marlin-aot) JAVA_OPTS="$jvm_opts -XX:AOTCache=$here/build/marlin.aot" \
      "$here/marlin/build/install/frameworks-marlin/bin/frameworks-marlin" >"$log" 2>&1 & ;;
    # The same heap limit as the JVM apps; a native image takes -Xmx too.
    marlin-native) "$here/marlin/build/native/nativeCompile/frameworks-marlin" -Xmx512m >"$log" 2>&1 & ;;
    spring-boot) java $jvm_opts -jar "$here/spring-boot/build/libs/app.jar" >"$log" 2>&1 & ;;
    quarkus) java $jvm_opts -jar "$here/quarkus/target/quarkus-app/quarkus-run.jar" >"$log" 2>&1 & ;;
    nestjs) ADAPTER=express WORKERS="$workers" node "$here/nestjs/dist/main.js" >"$log" 2>&1 & ;;
    nestjs-fastify) ADAPTER=fastify WORKERS="$workers" node "$here/nestjs/dist/main.js" >"$log" 2>&1 & ;;
    fastapi)
      "$here/fastapi/.venv/bin/uvicorn" app:app --app-dir "$here/fastapi" --host 127.0.0.1 --port "$port" \
        --workers "$workers" --loop uvloop --http httptools --no-access-log --log-level warning >"$log" 2>&1 & ;;
  esac
  pid=$!
}

# What the app needs on disk besides its runtime (JDK, Node or Python), in MB.
app_size() {
  local kb
  case "$1" in
    marlin) kb=$(du -sk "$here/marlin/build/install/frameworks-marlin/lib" | cut -f1) ;;
    marlin-aot) kb=$(du -sk "$here/marlin/build/install/frameworks-marlin/lib" "$here/build/marlin.aot" | awk '{s+=$1} END {print s}') ;;
    marlin-native) kb=$(du -sk "$here/marlin/build/native/nativeCompile/frameworks-marlin" | cut -f1) ;;
    spring-boot) kb=$(du -sk "$here/spring-boot/build/libs/app.jar" | cut -f1) ;;
    quarkus) kb=$(du -sk "$here/quarkus/target/quarkus-app" | cut -f1) ;;
    nestjs|nestjs-fastify)
      kb=$(( $(du -sk "$here/nestjs/node_modules" "$here/nestjs/dist" | awk '{s+=$1} END {print s}') \
        - $(du -sk "$here/nestjs/node_modules/typescript" "$here/nestjs/node_modules/@types" | awk '{s+=$1} END {print s}') )) ;;
    fastapi)
      local site; site=$(echo "$here"/fastapi/.venv/lib/python*/site-packages)
      kb=$(( $(du -sk "$site" | cut -f1) - $(du -sk "$site"/pip* | awk '{s+=$1} END {print s}') )) ;;
  esac
  echo $(( kb / 1024 ))
}

app_version() {
  case "$1" in
    marlin) echo "Black Marlin $(sed -n 's/^version=//p' "$root/gradle.properties") on Helidon $(sed -n 's/^helidon = "\(.*\)"/\1/p' "$root/gradle/libs.versions.toml"), marlin-data" ;;
    marlin-aot) echo "$(app_version marlin), with Java's AOT cache from a training run" ;;
    marlin-native) echo "$(app_version marlin), as a native image ($("$GRAALVM_HOME/bin/native-image" --version 2>/dev/null | head -1))" ;;
    spring-boot) echo "Spring Boot $(sed -n 's/.*springframework.boot") version "\(.*\)"/\1/p' "$here/spring-boot/build.gradle.kts"), Web MVC on Tomcat, virtual threads, Spring Data JPA" ;;
    quarkus) echo "Quarkus $(sed -n 's:.*<quarkus.version>\(.*\)</quarkus.version>.*:\1:p' "$here/quarkus/pom.xml"), Quarkus REST, Hibernate ORM with Panache" ;;
    nestjs) echo "NestJS $(node -p "require('$here/nestjs/package.json').dependencies['@nestjs/core']") on Express, TypeORM, $workers processes" ;;
    nestjs-fastify) echo "NestJS $(node -p "require('$here/nestjs/package.json').dependencies['@nestjs/core']") on Fastify, TypeORM, $workers processes" ;;
    fastapi) echo "FastAPI $(sed -n 's/^fastapi==//p' "$here/fastapi/requirements.txt") on uvicorn $(sed -n 's/^uvicorn\[standard\]==//p' "$here/fastapi/requirements.txt") (uvloop, httptools), SQLAlchemy async, $workers processes" ;;
  esac
}

# ---------------------------------------------------------------------------------------------
# Processes: the app may be several (Node's cluster, uvicorn's workers), so memory and CPU are
# summed over the process and its descendants.

pid=""
tree() {
  local p
  echo "$1"
  for p in $(pgrep -P "$1" 2>/dev/null || true); do tree "$p"; done
}
rss_mb() {
  local pids; pids=$(tree "$pid" | paste -sd, -)
  ps -o rss= -p "$pids" 2>/dev/null | awk '{s+=$1} END {printf "%d", s/1024}'
}
cpu_seconds() {
  local pids; pids=$(tree "$pid" | paste -sd, -)
  ps -o time= -p "$pids" 2>/dev/null | python3 -c '
import sys
total = 0.0
for line in sys.stdin:
    value = 0.0
    for part in line.strip().split(":"):
        value = value * 60 + float(part)
    total += value
print(f"{total:.2f}")'
}
stop_app() {
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    local children; children=$(tree "$pid" | tail -n +2)
    kill -TERM "$pid" 2>/dev/null || true
    for _ in $(seq 1 100); do kill -0 "$pid" 2>/dev/null || break; sleep 0.1; done
    kill -KILL "$pid" $children 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  fi
  pid=""
}
wait_for() {
  until curl -sf -o /dev/null "http://127.0.0.1:$port$1"; do
    kill -0 "$pid" 2>/dev/null || { echo "error: $2 exited before answering; see $here/build/$2.log" >&2; exit 1; }
    sleep 0.01
  done
}

container="marlin-bench-postgres-$$"
cleanup() {
  stop_app
  [ -n "${sampler:-}" ] && kill "$sampler" 2>/dev/null || true
  docker rm -f "$container" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# ---------------------------------------------------------------------------------------------

mkdir -p "$here/build" "$here/results"
if $build; then
  for f in $frameworks; do
    case "$f" in nestjs-fastify) [[ " $frameworks " == *" nestjs "* ]] && continue ;; esac
    echo "==> Building $f"
    build_app "$f"
  done
fi

echo "==> Starting Postgres ($image) as $container"
docker run -d --rm --name "$container" --label dev.blackmarlin.benchmark=frameworks \
  -e POSTGRES_USER=bench -e POSTGRES_PASSWORD=bench -e POSTGRES_DB=bench \
  -p 127.0.0.1::5432 "$image" -c max_connections=500 >/dev/null
# The image's init runs a temporary server on a socket only, so wait for TCP.
for _ in $(seq 1 120); do
  docker exec "$container" pg_isready -h 127.0.0.1 -U bench >/dev/null 2>&1 && break
  sleep 0.5
done
docker exec -i "$container" psql -q -v ON_ERROR_STOP=1 -U bench -d bench <"$here/schema.sql" >/dev/null
db_port="$(docker port "$container" 5432/tcp | head -1 | sed 's/.*://')"

# shellcheck source=../guard.sh
guard_force=$force
guard_skip=$smoke
guard_cool=$cool
. "$root/benchmarks/guard.sh"
guard_check

order='{"customer":"acme","lines":[{"sku":"A-1","quantity":2},{"sku":"B-7","quantity":1}]}'
bad_order='{"customer":"","lines":[{"sku":"A-1","quantity":0}]}'
# name | method | path | expected status
scenarios="plaintext|GET|/plaintext|200
json|GET|/json|200
validate|POST|/orders|201
db|GET|/db|200
queries-20|GET|/queries?count=20|200"

# Every app must do the same work: same bodies and content types, same validation, same rows.
check_app() {
  local f="$1" body status type
  body=$(curl -s "http://127.0.0.1:$port/plaintext")
  [ "$body" = "Hello, World!" ] || { echo "error: $f /plaintext answered '$body'" >&2; exit 1; }
  type=$(curl -s -o /dev/null -w '%{content_type}' "http://127.0.0.1:$port/plaintext")
  case "$type" in text/plain*) ;; *) echo "error: $f /plaintext answered Content-Type '$type', expected text/plain" >&2; exit 1 ;; esac
  type=$(curl -s -o /dev/null -w '%{content_type}' "http://127.0.0.1:$port/json")
  case "$type" in application/json*) ;; *) echo "error: $f /json answered Content-Type '$type', expected application/json" >&2; exit 1 ;; esac
  curl -s "http://127.0.0.1:$port/json" | python3 -c 'import json,sys; assert json.load(sys.stdin) == {"message": "Hello, World!"}' \
    || { echo "error: $f /json answered a different body" >&2; exit 1; }
  status=$(curl -s -o "$here/build/$f-order.json" -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d "$order" "http://127.0.0.1:$port/orders")
  [ "$status" = 201 ] || { echo "error: $f POST /orders answered $status, expected 201" >&2; exit 1; }
  python3 -c 'import json,sys,uuid; o=json.load(open(sys.argv[1])); uuid.UUID(o["id"]); assert (o["customer"], o["items"]) == ("acme", 2)' "$here/build/$f-order.json" \
    || { echo "error: $f POST /orders answered a different body" >&2; exit 1; }
  status=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d "$bad_order" "http://127.0.0.1:$port/orders")
  case "$status" in 400|422) ;; *) echo "error: $f accepted an invalid order with $status; it must validate" >&2; exit 1 ;; esac
  curl -s "http://127.0.0.1:$port/db" | python3 -c 'import json,sys; w=json.load(sys.stdin); assert set(w) == {"id","randomNumber"} and 1 <= w["id"] <= 10000' \
    || { echo "error: $f /db answered a different body" >&2; exit 1; }
  curl -s "http://127.0.0.1:$port/queries?count=20" | python3 -c 'import json,sys; ws=json.load(sys.stdin); assert len(ws) == 20 and all(set(w) == {"id","randomNumber"} for w in ws)' \
    || { echo "error: $f /queries?count=20 answered a different body" >&2; exit 1; }
}

# The headers an app adds to /json beyond what HTTP needs: the work it does per request that the
# bodies don't show, such as security headers and request IDs. They go into the report.
app_headers() {
  curl -s -D - -o /dev/null "http://127.0.0.1:$port/json" | tr -d '\r' | sed 1d | cut -d: -f1 | grep . \
    | tr '[:upper:]' '[:lower:]' | grep -vxE 'date|content-length|content-type|connection|keep-alive|transfer-encoding|server' \
    | sort | paste -sd ' ' - | sed 's/ /, /g' || true
}

median() { tr ' ' '\n' | grep . | sort -n | awk '{a[NR]=$1} END {print a[int((NR+1)/2)]}'; }

stamp="$(date +%Y-%m-%d-%H%M)"
report="$here/results/$stamp$($smoke && echo -smoke || true).md"
startup_rows=""
load_rows=""
machine_rows=""
versions=""
header_rows=""
pivot="$here/build/pivot-$$.tsv"
: >"$pivot"

for f in $frameworks; do
  echo "==> $f"
  # The app before heated the CPU: each app starts at full speed, or the comparison means nothing.
  guard_settle "$f"
  firsts=""; dbs=""
  for run in $(seq 1 "$starts"); do
    start=$(now_ms)
    start_app "$f"
    wait_for /json "$f"
    first=$(( $(now_ms) - start ))
    wait_for /db "$f"
    first_db=$(( $(now_ms) - start ))
    firsts+=" $first"; dbs+=" $first_db"
    if [ "$run" -lt "$starts" ]; then stop_app; fi
  done
  check_app "$f"
  headers=$(app_headers)
  header_rows+="| $f | ${headers:-none} |"$'\n'
  sleep 2
  idle_rss=$(rss_mb)
  echo "    first response $(echo "$firsts" | median) ms, idle $idle_rss MB"

  peak_file="$here/build/$f-peak"
  echo "$idle_rss" >"$peak_file"
  ( while kill -0 "$pid" 2>/dev/null; do
      now=$(rss_mb); [ "${now:-0}" -gt "$(cat "$peak_file")" ] && echo "$now" >"$peak_file"; sleep 0.5
    done ) &
  sampler=$!

  if ! $smoke; then
    index=0
    while IFS='|' read -r name method path status; do
      index=$((index + 1))
      args=()
      [ "$method" = POST ] && args=(-m POST -H "Content-Type: application/json" -d "$order")
      for c in $connections; do
        echo "    $name, $c connections: warm-up $warmup, then $duration"
        oha --no-tui -z "$warmup" -c "$c" ${args[@]+"${args[@]}"} "http://127.0.0.1:$port$path" >/dev/null
        cpu_before=$(cpu_seconds)
        oha --no-tui --output-format json -z "$duration" -c "$c" ${args[@]+"${args[@]}"} "http://127.0.0.1:$port$path" >"$here/build/$f-$name-$c.json"
        cpu_after=$(cpu_seconds)
        load_rows+="$(python3 - "$here/build/$f-$name-$c.json" "$f" "$name" "$c" "$status" "$cpu_before" "$cpu_after" "$pivot" "$index" <<'EOF'
import json, sys
path, framework, scenario, conns, expected, before, after, pivot, index = sys.argv[1:]
data = json.load(open(path))
s, p = data["summary"], data.get("latencyPercentiles", {})
codes = {str(k): v for k, v in data.get("statusCodeDistribution", {}).items()}
# oha cancels the requests still in flight when the time is up; those aren't the app's failures.
errors = sum(n for e, n in data.get("errorDistribution", {}).items() if e != "aborted due to deadline")
total = sum(codes.values()) + errors
ok = codes.get(expected, 0)
rps = ok / s["total"] if s.get("total") else 0
cpu = float(after) - float(before)
ms = lambda key: f"{p[key] * 1000:.2f}" if p.get(key) is not None else "-"
per_cpu = f"{ok / cpu:,.0f}" if cpu > 0 else "-"
print(f"{index}\t{conns}\t| {scenario} | {conns} | {framework} | {rps:,.0f} | {ms('p50')} | {ms('p99')} | {ms('p99.9')} | {per_cpu} | {100 * ok / total if total else 0:.2f}% |")
with open(pivot, "a") as out:
    out.write(f"{scenario}\t{conns}\t{framework}\t{rps:.0f}\n")
EOF
)"$'\n'
      done
    done <<<"$scenarios"
  fi

  kill "$sampler" 2>/dev/null || true; wait "$sampler" 2>/dev/null || true; sampler=""
  $smoke || guard_part_end "$f"
  machine_rows+="| $f | $guard_part_status |"$'\n'
  # Still the same answers after the load, not an error mode that answers fast.
  $smoke || check_app "$f"
  peak=$(cat "$peak_file")
  after=$(rss_mb)
  size=$(app_size "$f")
  startup_rows+="| $f | $(echo "$firsts" | median) | $(echo "$dbs" | median) | $idle_rss | $($smoke && echo - || echo "$peak") | $($smoke && echo - || echo "$after") | $size |"$'\n'
  versions+="| $f | $(app_version "$f") |"$'\n'
  stop_app
done

{
  echo "# Framework benchmark, $stamp"
  echo
  $smoke && echo "**Smoke run: every app built, started and checked once, without load.**" && echo
  guard_banner
  echo "| Setting | Value |"
  echo "| --- | --- |"
  guard_rows
  echo "| Physical cores | $(sysctl -n hw.physicalcpu 2>/dev/null || nproc) |"
  echo "| JVM options | \`$jvm_opts\` |"
  echo "| Node | $(node -v) |"
  echo "| Python | $(python3 -V 2>&1 | cut -d' ' -f2) |"
  echo "| Postgres | $image in Docker ($(docker info --format '{{.NCPU}} CPUs' 2>/dev/null)), 10,000 rows, a pool of $pool connections per process |"
  $smoke || echo "| Load | $(oha --version | head -1), $duration per scenario after a $warmup warm-up, on the same machine |"
  echo
  echo "| App | Stack |"
  echo "| --- | --- |"
  printf '%s' "$versions"
  echo
  if ! $smoke; then
    echo "## Machine per app"
    echo
    echo "Before each app the run waits up to ${cool} s for the CPU to come back to full speed and the"
    echo "load to settle, and checks again after the app's load. Compare only apps at full speed throughout."
    echo
    echo "| App | Machine |"
    echo "| --- | --- |"
    printf '%s' "$machine_rows"
    echo
  fi
  echo "## Work per request"
  echo
  echo "Every app passed the same checks before it was measured: the same bodies and content types,"
  echo "an invalid order refused, and rows of the same shape; and again after its load. The headers"
  echo "each adds to /json show work the bodies don't: security headers, request IDs and the like."
  echo
  echo "| App | Headers added to /json |"
  echo "| --- | --- |"
  printf '%s' "$header_rows"
  echo
  echo "## Startup and memory"
  echo
  echo "First response is the time from launching the process to the first 200 from /json; first"
  echo "DB response adds the first /db; each is the median of $starts start(s). RSS is summed over every process"
  echo "of the app. App size is what ships besides the runtime (JDK, Node or Python)."
  echo
  echo "| App | First response (ms) | First DB response (ms) | Idle RSS (MB) | Peak RSS (MB) | RSS after load (MB) | App size (MB) |"
  echo "| --- | --- | --- | --- | --- | --- | --- |"
  printf '%s' "$startup_rows"
  if ! $smoke; then
    echo
    echo "## Requests per second"
    echo
    python3 - "$pivot" "$frameworks" <<'EOF'
import sys
rows, names = {}, sys.argv[2].split()
for line in open(sys.argv[1]):
    scenario, conns, framework, rps = line.rstrip("\n").split("\t")
    rows.setdefault((scenario, conns), {})[framework] = int(rps)
print("| Scenario | Connections | " + " | ".join(names) + " |")
print("| --- | --- | " + " | ".join("---" for _ in names) + " |")
for (scenario, conns), by in rows.items():
    best = max(by.values())
    cells = [(f"**{by[n]:,}**" if by[n] == best else f"{by[n]:,}") if n in by else "-" for n in names]
    print(f"| {scenario} | {conns} | " + " | ".join(cells) + " |")
EOF
    echo
    echo "## Latency and CPU cost"
    echo
    echo "Requests per CPU-second divides the requests answered by the CPU time the app used (oha's"
    echo "own CPU is not counted). OK is the share of responses with the expected status; requests oha"
    echo "cancels when the time is up are left out."
    echo
    echo "| Scenario | Connections | App | Requests/s | p50 (ms) | p99 (ms) | p99.9 (ms) | Requests per CPU-s | OK |"
    echo "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"
    printf '%s' "$load_rows" | sort -s -t$'\t' -k1,1n -k2,2n | cut -f3-
  fi
} >"$report"
rm -f "$pivot"

echo
cat "$report"
echo
echo "Saved $report"
