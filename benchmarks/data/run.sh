#!/usr/bin/env bash
# Compares marlin-data's generated repositories with hand-written SQL on Db and with Spring Data
# JPA on Hibernate: the same six operations on the same Postgres, measured with JMH. Results go
# to benchmarks/data/results/ as Markdown and JMH JSON, with the machine and settings.
#
#   benchmarks/data/run.sh                     # every stack and operation; about 20 minutes
#   benchmarks/data/run.sh --only findById     # operations matching a regex
#   benchmarks/data/run.sh --stacks marlin,jpa # some stacks
#   benchmarks/data/run.sh --smoke             # checks the harness in about a minute; numbers mean nothing
#   benchmarks/data/run.sh --force             # record even if the machine check fails (marked forced)
#   benchmarks/data/run.sh --prof gc           # with a JMH profiler: gc adds bytes allocated per operation
#   benchmarks/data/run.sh --mongo             # marlin-mongo against the MongoDB driver by hand instead
#
# Needs Docker: it starts its own Postgres (or MongoDB) container and removes it afterwards. Laptop numbers
# compare stacks on one machine; publish only runs on documented hardware (benchmarks/README.md).
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
here="$root/benchmarks/data"
suite="DataBenchmark"
only=""
stacks=""
mongo=false
smoke=false
force=false
prof=""
image=""

while [ $# -gt 0 ]; do
  case "$1" in
    --only) only="$2"; shift 2 ;;
    --mongo) mongo=true; shift ;;
    --stacks) stacks="$2"; shift 2 ;;
    --image) image="$2"; shift 2 ;;
    --smoke) smoke=true; shift ;;
    --force) force=true; shift ;;
    --prof) prof="$2"; shift 2 ;;
    -h|--help) sed -n '2,15p' "$0"; exit 0 ;;
    *) echo "error: unknown option $1. See $0 --help." >&2; exit 1 ;;
  esac
done

if ! docker info >/dev/null 2>&1; then
  echo "error: Docker isn't running. Start it; the benchmark runs its own database container." >&2
  exit 1
fi

if $mongo; then
  suite="MongoBenchmark"
  stacks="${stacks:-marlin,driver}"
  image="${image:-mongo:8}"
else
  stacks="${stacks:-marlin,jdbc,jpa}"
  image="${image:-postgres:17-alpine}"
fi
only="$suite${only:+.*($only)}"

echo "==> Building the benchmark"
(cd "$root" && ./gradlew --quiet :benchmarks:data:installDist)
app="$here/build/install/data/bin/data"

if $mongo; then
  container="marlin-bench-mongo-$$"
  echo "==> Starting MongoDB ($image) as $container"
  docker run -d --rm --name "$container" --label dev.blackmarlin.benchmark=data -p 127.0.0.1::27017 "$image" >/dev/null
  trap 'docker rm -f "$container" >/dev/null 2>&1 || true' EXIT
  for _ in $(seq 1 120); do
    docker exec "$container" mongosh --quiet --eval 'db.runCommand({ping: 1}).ok' >/dev/null 2>&1 && break
    sleep 0.5
  done
  port="$(docker port "$container" 27017/tcp | head -1 | sed 's/.*://')"
  export BENCH_MONGO_URL="mongodb://127.0.0.1:$port"
else
  container="marlin-bench-postgres-$$"
  echo "==> Starting Postgres ($image) as $container"
  docker run -d --rm --name "$container" --label dev.blackmarlin.benchmark=data \
    -e POSTGRES_USER=bench -e POSTGRES_PASSWORD=bench -e POSTGRES_DB=bench \
    -p 127.0.0.1::5432 "$image" >/dev/null
  trap 'docker rm -f "$container" >/dev/null 2>&1 || true' EXIT
  # The image's init runs a temporary server on a socket only, so wait for TCP.
  for _ in $(seq 1 120); do
    docker exec "$container" pg_isready -h 127.0.0.1 -U bench >/dev/null 2>&1 && break
    sleep 0.5
  done
  port="$(docker port "$container" 5432/tcp | head -1 | sed 's/.*://')"
  export BENCH_DB_URL="jdbc:postgresql://127.0.0.1:$port/bench" BENCH_DB_USER=bench BENCH_DB_PASSWORD=bench
fi

# shellcheck source=../guard.sh
guard_force=$force
guard_skip=$smoke
. "$root/benchmarks/guard.sh"
guard_check

if $smoke; then
  jmh=(-f 1 -wi 1 -w 1s -i 1 -r 1s)
else
  jmh=(-f 1 -wi 3 -w 5s -i 5 -r 5s)
fi
jmh+=(-foe true)   # a failing benchmark fails the run
if [ -n "$prof" ]; then jmh+=(-prof "$prof"); fi

stamp="$(date +%Y-%m-%d-%H%M)$($smoke && echo -smoke || true)"
mkdir -p "$here/results"
json="$here/results/$stamp.json"
text="$here/results/$stamp.txt"
echo "==> Running JMH: $only on $stacks"
"$app" "$only" -p "stack=$stacks" "${jmh[@]}" -rf json -rff "$json" | tee "$text"

guard_after
report="$here/results/$stamp.md"
{
  if $mongo; then echo "# marlin-mongo benchmark, $stamp"; else echo "# marlin-data benchmark, $stamp"; fi
  echo
  $smoke && echo "**Smoke run: one short iteration. The numbers mean nothing.**" && echo
  guard_banner
  echo "| | |"
  echo "| --- | --- |"
  guard_rows
  if $mongo; then echo "| MongoDB | $image in Docker on the same machine, one node |"; else echo "| Postgres | $image in Docker on the same machine |"; fi
  echo "| JMH | ${jmh[*]}, one thread, average time per operation |"
  if $mongo; then
    echo "| Stacks | marlin: generated repository and codec; driver: MongoDB Java driver with org.bson.Document by hand |"
  else
    echo "| Stacks | marlin: generated repository; jdbc: hand-written SQL on Db; jpa: Spring Data JPA 4.2 on Hibernate 7.4 with HikariCP |"
  fi
  echo
  echo '```text'
  sed -n '/^Benchmark /,$p' "$text"
  echo '```'
} > "$report"
echo "==> Report: $report"
