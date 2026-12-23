#!/usr/bin/env bash
# Rebuilds the .js and .d.ts files of the runtime, the cache and the framework bindings from the .ts
# files here, for `marlin ts-client --package`, which ships JavaScript and declarations without
# needing TypeScript itself. Run it after changing a .ts file here, with the TypeScript compiler as
# the argument; its node_modules also needs @types/react, vue and @angular/core:
#   cli/templates/ts-client/compile.sh path/to/node_modules/.bin/tsc
# The end-to-end script runs it into a temporary folder and fails if the files here differ.
set -euo pipefail
tsc="$1"
here="$(cd "$(dirname "$0")" && pwd)"
out="${2:-$here}"
work="$(mktemp -d)"
files=(runtime cache react vue svelte angular)
sources=()
for f in "${files[@]}"; do
  cp "$here/$f.ts" "$work/"
  sources+=("$work/$f.ts")
done
# The bindings import their framework's types from the compiler's node_modules.
ln -s "$(cd "$(dirname "$tsc")/.." && pwd)" "$work/node_modules"
"$tsc" --strict --target es2022 --lib es2022,dom --module es2022 --moduleResolution bundler --declaration \
  --outDir "$work/out" "${sources[@]}"
for f in "${files[@]}"; do
  cp "$work/out/$f.js" "$work/out/$f.d.ts" "$out/"
done
rm -r "$work"
