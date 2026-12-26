#!/usr/bin/env bash
# Micro-benchmarks of Marlin's hot paths with JMH (ADR 0046): one request through the whole
# pipeline in process (no socket), finding a route among 20 to 500, and JSON writing and reading,
# with Jackson and with the libraries that could replace it.
# Every benchmark reports the bytes it allocates per operation (-prof gc). Results go to
# benchmarks/jmh/results/ as Markdown and JMH JSON, with the machine and settings.
#
#   benchmarks/jmh/run.sh                        # every benchmark; about 15 minutes
#   benchmarks/jmh/run.sh --only Router          # benchmarks matching a regex
#   benchmarks/jmh/run.sh --smoke                # checks the harness in about a minute; numbers mean nothing
#   benchmarks/jmh/run.sh --force                # record even if the machine check fails (marked forced)
#
# To find where the time goes, see benchmarks/PROFILING.md.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
here="$root/benchmarks/jmh"
only="dev.blackmarlin.bench.jmh"
smoke=false
force=false

while [ $# -gt 0 ]; do
  case "$1" in
    --only) only="$2"; shift 2 ;;
    --smoke) smoke=true; shift ;;
    --force) force=true; shift ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "error: unknown option $1. See $0 --help." >&2; exit 1 ;;
  esac
done

echo "==> Building the benchmarks"
(cd "$root" && ./gradlew --quiet :benchmarks:jmh:installDist)
app="$here/build/install/jmh/bin/jmh"

# shellcheck source=../guard.sh
guard_force=$force
guard_skip=$smoke
. "$root/benchmarks/guard.sh"
guard_check

if $smoke; then
  jmh=(-f 1 -wi 1 -w 1s -i 1 -r 1s)
else
  jmh=(-f 2 -wi 3 -w 3s -i 5 -r 3s)
fi
jmh+=(-foe true -prof gc)   # a failing benchmark fails the run; bytes allocated per operation

stamp="$(date +%Y-%m-%d-%H%M)$($smoke && echo -smoke || true)"
mkdir -p "$here/results"
json="$here/results/$stamp.json"
text="$here/results/$stamp.txt"
echo "==> Running JMH: $only"
"$app" "$only" "${jmh[@]}" -rf json -rff "$json" | tee "$text"
guard_after

report="$here/results/$stamp.md"
{
  echo "# Hot-path micro-benchmarks, $stamp"
  echo
  $smoke && echo "**Smoke run: one short iteration. The numbers mean nothing.**" && echo
  guard_banner
  echo "| | |"
  echo "| --- | --- |"
  guard_rows
  echo "| JMH | ${jmh[*]}, one thread, average time per operation |"
  echo
  echo "Time per operation (ns/op) and bytes allocated per operation (gc.alloc.rate.norm, B/op)."
  echo "RequestBenchmark runs the whole pipeline in process; RouterBenchmark looks among 20 to 500"
  echo "routes; JsonBenchmark writes and reads the request benchmark's records; JsonLibrariesBenchmark"
  echo "writes and reads the same records with Marlin's Json, plain Jackson, a Jackson streaming codec"
  echo "and DSL-JSON."
  echo
  echo '```text'
  sed -n '/^Benchmark /,$p' "$text" | grep -E '^Benchmark +\(|^Benchmark +Mode|ns/op|alloc\.rate\.norm'
  echo '```'
} > "$report"
echo "==> Report: $report"
