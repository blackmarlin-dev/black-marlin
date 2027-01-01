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
#   benchmarks/frameworks/run.sh --suite data             # another suite (ADR 0088): data, queries or clients
#
# Suites: routes (the default: the five routes above); data (find, list, insert and a versioned
# update through each ORM: Marlin, Spring Boot, Quarkus, NestJS); queries (a join and a report
# through Marlin's two query builders and TypeORM's); clients (a GET and a POST to an upstream
# through each HTTP client). An entry such as marlin:typeorm starts the app with that variant.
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
suite=routes
frameworks_given=false
jvm_opts="-Xmx512m -XX:+UseCompactObjectHeaders"

while [ $# -gt 0 ]; do
  case "$1" in
    --frameworks) frameworks="$2"; frameworks_given=true; shift 2 ;;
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
    --suite) suite="$2"; shift 2 ;;
    -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
    *) echo "error: unknown option $1. See $0 --help." >&2; exit 1 ;;
  esac
done

# Each suite's entries; an entry app:variant starts the app with VARIANT set.
case "$suite" in
  routes) entries="$all" ;;
  data) entries="marlin spring-boot quarkus nestjs" ;;
  queries) entries="marlin:typed marlin:typeorm nestjs" ;;
  clients) entries="marlin:http marlin:interface spring-boot:rest-client spring-boot:http-interface spring-boot:rest-template quarkus nestjs:http-service nestjs:axios nestjs:undici" ;;
  *) echo "error: unknown suite '$suite'. Pick from: routes, data, queries, clients." >&2; exit 1 ;;
esac
$frameworks_given || frameworks="$entries"
for f in $frameworks; do
  case " $entries " in *" $f "*) ;; *) echo "error: suite $suite has no entry '$f'. Pick from: $entries." >&2; exit 1 ;; esac
done
# The apps to build: each entry's app, once.
apps=$(for f in $frameworks; do echo "${f%%:*}"; done | awk '!seen[$0]++' | paste -sd ' ' -)
need() { command -v "$1" >/dev/null || { echo "error: $1 isn't installed. $2" >&2; exit 1; }; }
need java "Install a JDK 25 (sdk install java 25-tem)."
need node "Install Node 20 or later (nvm install --lts)."
need python3 "Install Python 3.10 or later."
need docker "Install Docker; the benchmark runs its own Postgres container."
$smoke || need oha "Install it with 'brew install oha' or 'cargo install oha', or run '$0 --smoke'."
# Checked before anything builds, so a missing GraalVM doesn't stop the run halfway.
if $build && [[ " $apps " == *" marlin-native "* ]] && [ -z "${GRAALVM_HOME:-}" ]; then
  echo "error: marlin-native needs GRAALVM_HOME set to a GraalVM for JDK 25, such as" \
    "GRAALVM_HOME=~/.sdkman/candidates/java/25.0.1-graalce (sdk install java 25.0.1-graalce)." \
    "Or leave it out: --frameworks \"${apps/marlin-native/}\"." | tr -s ' ' >&2
  exit 1
fi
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
  local log="$here/build/${1/:/-}.log"
  export PORT="$port" DB_HOST=127.0.0.1 DB_PORT="$db_port" DB_POOL="$pool"
  if [[ "$1" == *:* ]]; then export VARIANT="${1#*:}"; else unset VARIANT; fi
  case "${1%%:*}" in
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

# What an entry's variant runs, for the report.
variant_name() {
  case "$1" in
    marlin:typed) echo ", ADR 0085's typed query builder" ;;
    marlin:typeorm) echo ", ADR 0086's query builder in TypeORM's syntax" ;;
    nestjs) [ "$suite" = queries ] && echo ", TypeORM's QueryBuilder" || true ;;
    marlin:http) echo ", marlin-client's Http by hand" ;;
    marlin:interface) echo ", a marlin-client @HttpClient interface" ;;
    spring-boot:rest-client) echo ", RestClient (JDK HttpClient underneath)" ;;
    spring-boot:http-interface) echo ", an @HttpExchange interface on RestClient" ;;
    spring-boot:rest-template) echo ", RestTemplate (deprecated for removal in Spring Framework 7)" ;;
    quarkus) [ "$suite" = clients ] && echo ", Quarkus REST Client" || true ;;
    nestjs:http-service) echo ", HttpService from @nestjs/axios $(node -p "require('$here/nestjs/package.json').dependencies['@nestjs/axios']")" ;;
    nestjs:axios) echo ", axios $(node -p "require('$here/nestjs/package.json').dependencies.axios") on its own" ;;
    nestjs:undici) echo ", undici $(node -p "require('$here/nestjs/package.json').dependencies.undici")'s request()" ;;
    *) true ;;
  esac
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
# Shows why an app failed: the log's errors first, since a stack trace's root cause is often
# above its last 40 lines, then the end of the log.
show_log() {
  echo "Errors in $1:" >&2
  { grep -E "Caused by|FATAL|ERROR|Error:" "$1" || true; } | head -n 12 >&2
  echo "The end of $1:" >&2
  tail -n 40 "$1" >&2
}
# Waits for the app to answer $1. An app that exits, or doesn't answer in 120 s, ends the run
# with its log: CI keeps no build folder, so the log has to be in the output.
wait_for() {
  local log="$here/build/${2/:/-}.log" deadline=$((SECONDS + 120))
  until curl -sf -o /dev/null "http://127.0.0.1:$port$1"; do
    if ! kill -0 "$pid" 2>/dev/null; then
      echo "error: $2 exited before answering $1." >&2
      show_log "$log"
      exit 1
    fi
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "error: $2 didn't answer $1 within 120 s." >&2
      show_log "$log"
      exit 1
    fi
    sleep 0.01
  done
}

container="marlin-bench-postgres-$$"
cleanup() {
  stop_app
  [ -n "${upstream_pid:-}" ] && kill -TERM "$upstream_pid" 2>/dev/null || true
  [ -n "${sampler:-}" ] && kill "$sampler" 2>/dev/null || true
  docker rm -f "$container" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# ---------------------------------------------------------------------------------------------

mkdir -p "$here/build" "$here/results"
if $build; then
  for f in $apps; do
    case "$f" in nestjs-fastify) [[ " $apps " == *" nestjs "* ]] && continue ;; esac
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
seed_orders() { docker exec -i "$container" psql -q -v ON_ERROR_STOP=1 -U bench -d bench <"$here/orders.sql" >/dev/null; }
seed_orders
if [ "$suite" = queries ]; then
  # psql writes the expected answers inside the container; copy them out.
  docker exec -i -w /tmp "$container" sh -c 'mkdir -p build && psql -q -t -A -v ON_ERROR_STOP=1 -U bench -d bench' \
    <"$here/expected-queries.sql" >/dev/null
  for q in orders report; do docker cp "$container:/tmp/build/expected-query-$q.json" "$here/build/" >/dev/null; done
fi
db_port="$(docker port "$container" 5432/tcp | head -1 | sed 's/.*://')"

# The clients suite's upstream: the engines benchmark app, on its own port. Its CPU isn't counted.
upstream_port=$((port + 1))
upstream_pid=""
if [ "$suite" = clients ]; then
  (cd "$root" && ./gradlew --quiet :benchmarks:engines:installDist)
  echo "==> Starting the upstream (benchmarks/engines) on $upstream_port"
  JAVA_OPTS="$jvm_opts" "$root/benchmarks/engines/build/install/engines/bin/engines" --marlin.server.port="$upstream_port" \
    --marlin.server.host=127.0.0.1 --marlin.log.level=warn >"$here/build/upstream.log" 2>&1 &
  upstream_pid=$!
  until curl -sf -o /dev/null "http://127.0.0.1:$upstream_port/json"; do
    kill -0 "$upstream_pid" 2>/dev/null || { echo "error: the upstream exited; see $here/build/upstream.log" >&2; exit 1; }
    sleep 0.05
  done
fi
export UPSTREAM="http://127.0.0.1:$upstream_port"

# shellcheck source=../guard.sh
guard_force=$force
guard_skip=$smoke
guard_cool=$cool
. "$root/benchmarks/guard.sh"
guard_check

order='{"customer":"acme","lines":[{"sku":"A-1","quantity":2},{"sku":"B-7","quantity":1}]}'
bad_order='{"customer":"","lines":[{"sku":"A-1","quantity":0}]}'
new_order='{"customerId":7,"total":12.5}'
bad_new_order='{"customerId":0,"total":-1}'
# name | method | path | expected status | body (for POST and PUT)
case "$suite" in
  routes) scenarios="plaintext|GET|/plaintext|200|
json|GET|/json|200|
validate|POST|/orders|201|$order
db|GET|/db|200|
queries-20|GET|/queries?count=20|200|" ;;
  data) scenarios="data-find|GET|/data/order|200|
data-list|GET|/data/orders?status=PAID|200|
data-insert|POST|/data/orders|201|$new_order
data-update|PUT|/data/order|200|" ;;
  queries) scenarios="query-join|GET|/query/orders?country=NG|200|
query-report|GET|/query/report?country=NG|200|" ;;
  clients) scenarios="client-get|GET|/client/json|200|
client-post|GET|/client/order|200|" ;;
esac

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
  status=$(curl -s -o "$here/build/$slug-order.json" -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d "$order" "http://127.0.0.1:$port/orders")
  [ "$status" = 201 ] || { echo "error: $f POST /orders answered $status, expected 201" >&2; exit 1; }
  python3 -c 'import json,sys,uuid; o=json.load(open(sys.argv[1])); uuid.UUID(o["id"]); assert (o["customer"], o["items"]) == ("acme", 2)' "$here/build/$slug-order.json" \
    || { echo "error: $f POST /orders answered a different body" >&2; exit 1; }
  status=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d "$bad_order" "http://127.0.0.1:$port/orders")
  case "$status" in 400|422) ;; *) echo "error: $f accepted an invalid order with $status; it must validate" >&2; exit 1 ;; esac
  curl -s "http://127.0.0.1:$port/db" | python3 -c 'import json,sys; w=json.load(sys.stdin); assert set(w) == {"id","randomNumber"} and 1 <= w["id"] <= 10000' \
    || { echo "error: $f /db answered a different body" >&2; exit 1; }
  curl -s "http://127.0.0.1:$port/queries?count=20" | python3 -c 'import json,sys; ws=json.load(sys.stdin); assert len(ws) == 20 and all(set(w) == {"id","randomNumber"} for w in ws)' \
    || { echo "error: $f /queries?count=20 answered a different body" >&2; exit 1; }
}

# The suite's own routes give the same answers in every app. Ids and totals are compared as
# numbers: TypeORM gives bigint and numeric columns as strings.
check_suite() {
  local f="$1" status
  case "$suite" in
    data)
      curl -s "http://127.0.0.1:$port/data/order" | python3 -c '
import json, sys
o = json.load(sys.stdin)
assert set(o) == {"id", "customerId", "status", "total", "version", "createdAt"}, o
assert 1 <= int(o["id"]) <= 100000 and o["createdAt"]' || { echo "error: $f /data/order answered a different body" >&2; exit 1; }
      curl -s "http://127.0.0.1:$port/data/orders?status=PAID" | python3 -c '
import json, sys
rows = json.load(sys.stdin)
assert [int(o["id"]) for o in rows] == list(range(1, 200, 4)), [o.get("id") for o in rows][:5]
assert all(o["status"] == "PAID" and float(o["total"]) == (int(o["id"]) % 1000) + 0.99 for o in rows)' \
        || { echo "error: $f /data/orders?status=PAID answered other rows than the 50 newest paid orders" >&2; exit 1; }
      status=$(curl -s -o "$here/build/$slug-new-order.json" -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
        -d "$new_order" "http://127.0.0.1:$port/data/orders")
      [ "$status" = 201 ] || { echo "error: $f POST /data/orders answered $status, expected 201" >&2; exit 1; }
      python3 -c '
import json, sys
o = json.load(open(sys.argv[1]))
# Versions start at 0, except TypeORM'"'"'s @VersionColumn, which starts at 1.
assert (o["customerId"], o["status"], float(o["total"]), int(o["version"]) in (0, 1)) == (7, "NEW", 12.5, True), o
assert int(o["id"]) > 100000 and o["createdAt"]' "$here/build/$slug-new-order.json" \
        || { echo "error: $f POST /data/orders answered a different body" >&2; exit 1; }
      status=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d "$bad_new_order" "http://127.0.0.1:$port/data/orders")
      case "$status" in 400|422) ;; *) echo "error: $f accepted an invalid new order with $status; it must validate" >&2; exit 1 ;; esac
      curl -s -X PUT "http://127.0.0.1:$port/data/order" | python3 -c '
import json, sys
o = json.load(sys.stdin)
assert set(o) == {"id", "customerId", "status", "total", "version", "createdAt"} and int(o["version"]) >= 1, o' \
        || { echo "error: $f PUT /data/order answered a different body" >&2; exit 1; }
      ;;
    clients)
      curl -s "http://127.0.0.1:$port/client/json" | python3 -c 'import json,sys; assert json.load(sys.stdin) == {"message": "Hello, World!"}' \
        || { echo "error: $f /client/json answered other than the upstream" >&2; exit 1; }
      curl -s "http://127.0.0.1:$port/client/order" | python3 -c '
import json, sys, uuid
o = json.load(sys.stdin)
uuid.UUID(o["id"])
assert (o["customer"], o["items"]) == ("acme", 2), o' || { echo "error: $f /client/order answered other than the upstream" >&2; exit 1; }
      ;;
    queries)
      for q in orders report; do
        curl -s "http://127.0.0.1:$port/query/$q?country=NG" >"$here/build/$slug-query-$q.json"
        python3 - "$here/build/$slug-query-$q.json" "$here/build/expected-query-$q.json" <<'EOF' \
          || { echo "error: $f /query/$q?country=NG answered other rows than the SQL gives; compare $here/build/$slug-query-$q.json" >&2; exit 1; }
import json, sys
got, want = json.load(open(sys.argv[1])), json.load(open(sys.argv[2]))
norm = lambda rows: [{k: (float(v) if k in ("total", "id", "customerId", "orders") else v) for k, v in r.items() if k != "createdAt"} for r in rows]
assert norm(got) == norm(want), (norm(got)[:2], norm(want)[:2])
EOF
      done
      ;;
  esac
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
report="$here/results/$stamp$([ "$suite" = routes ] || echo "-$suite")$($smoke && echo -smoke || true).md"
startup_rows=""
load_rows=""
machine_rows=""
versions=""
header_rows=""
pivot="$here/build/pivot-$$.tsv"
: >"$pivot"

for f in $frameworks; do
  slug="${f/:/-}"
  echo "==> $f"
  # The app before changed the orders: each app of the data suite starts on the same rows.
  if [ "$suite" = data ]; then seed_orders; fi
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
  check_suite "$f"
  headers=$(app_headers)
  header_rows+="| $f | ${headers:-none} |"$'\n'
  sleep 2
  idle_rss=$(rss_mb)
  echo "    first response $(echo "$firsts" | median) ms, idle $idle_rss MB"

  peak_file="$here/build/$slug-peak"
  echo "$idle_rss" >"$peak_file"
  ( while kill -0 "$pid" 2>/dev/null; do
      now=$(rss_mb); [ "${now:-0}" -gt "$(cat "$peak_file")" ] && echo "$now" >"$peak_file"; sleep 0.5
    done ) &
  sampler=$!

  if ! $smoke; then
    index=0
    while IFS='|' read -r name method path status body; do
      index=$((index + 1))
      args=()
      [ "$method" != GET ] && args=(-m "$method")
      [ -n "$body" ] && args+=(-H "Content-Type: application/json" -d "$body")
      for c in $connections; do
        echo "    $name, $c connections: warm-up $warmup, then $duration"
        oha --no-tui -z "$warmup" -c "$c" ${args[@]+"${args[@]}"} "http://127.0.0.1:$port$path" >/dev/null
        cpu_before=$(cpu_seconds)
        oha --no-tui --output-format json -z "$duration" -c "$c" ${args[@]+"${args[@]}"} "http://127.0.0.1:$port$path" >"$here/build/$slug-$name-$c.json"
        cpu_after=$(cpu_seconds)
        load_rows+="$(python3 - "$here/build/$slug-$name-$c.json" "$f" "$name" "$c" "$status" "$cpu_before" "$cpu_after" "$pivot" "$index" <<'EOF'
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
  $smoke || [ "$suite" = data ] || check_suite "$f"
  peak=$(cat "$peak_file")
  after=$(rss_mb)
  size=$(app_size "${f%%:*}")
  startup_rows+="| $f | $(echo "$firsts" | median) | $(echo "$dbs" | median) | $idle_rss | $($smoke && echo - || echo "$peak") | $($smoke && echo - || echo "$after") | $size |"$'\n'
  versions+="| $f | $(app_version "${f%%:*}")$(variant_name "$f") |"$'\n'
  stop_app
done

{
  echo "# Framework benchmark$([ "$suite" = routes ] || echo ", $suite suite"), $stamp"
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
  echo "| Postgres | $image in Docker ($(docker info --format '{{.NCPU}} CPUs' 2>/dev/null)), $([ "$suite" = routes ] && echo "10,000 rows" || echo "100,000 orders of 1,000 customers"), a pool of $pool connections per process |"
  [ "$suite" = clients ] && echo "| Upstream | the benchmarks/engines app (Marlin on Helidon) on port $upstream_port, on the same machine; its CPU isn't counted in requests per CPU-second |"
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
