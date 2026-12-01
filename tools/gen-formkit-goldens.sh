#!/usr/bin/env bash
# Bundles tools/formkit-goldens/entry.ts (which imports the REFERENCE FormKit TypeScript, read-only)
# with the reference's esbuild, then runs it to write the corpus and the golden files into
# formkit-core/src/testFixtures/resources/formkit/. The bundle goes to build/formkit-goldens/.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
node C:/TrajectoryPro/MissionFormKit/node_modules/esbuild/bin/esbuild tools/formkit-goldens/entry.ts \
  --bundle --platform=node --format=esm --outfile=build/formkit-goldens/entry.mjs
node build/formkit-goldens/entry.mjs "$ROOT"
