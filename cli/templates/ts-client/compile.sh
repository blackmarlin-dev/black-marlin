#!/usr/bin/env bash
# Rebuilds runtime.js and runtime.d.ts from runtime.ts, for `marlin ts-client --package`, which
# ships JavaScript and declarations without needing TypeScript itself. Run it after changing
# runtime.ts, with the TypeScript compiler as the argument:
#   cli/templates/ts-client/compile.sh path/to/node_modules/.bin/tsc
# The end-to-end script runs it into a temporary folder and fails if the files here differ.
set -euo pipefail
tsc="$1"
here="$(cd "$(dirname "$0")" && pwd)"
out="${2:-$here}"
work="$(mktemp -d)"
cp "$here/runtime.ts" "$work/runtime.ts"
"$tsc" --strict --target es2022 --lib es2022,dom --module es2022 --declaration --outDir "$work/out" "$work/runtime.ts"
cp "$work/out/runtime.js" "$work/out/runtime.d.ts" "$out/"
rm -r "$work"
