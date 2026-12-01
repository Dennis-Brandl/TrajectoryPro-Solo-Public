#!/usr/bin/env bash
# Copies the frozen conformance fixtures and sample workflows from the reference
# TrajectoryPro repo into engine/src/testFixtures/resources (the shared test kit, which the
# device suite runs too) and regenerates the index.txt files the kit reads them through.
# Read-only on the source.
set -euo pipefail
SRC=/c/TrajectoryPro
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CONF="$ROOT/engine/src/testFixtures/resources/conformance"
SAMPLES="$ROOT/engine/src/testFixtures/resources/samples"
mkdir -p "$CONF" "$SAMPLES"
rm -f "$SAMPLES"/*.WFmaster
FX="$SRC/MissionEngine/src/conformance/fixtures"
for d in validation execution parameters resources; do
  mkdir -p "$CONF/$d"
  cp "$FX/$d"/*.json "$CONF/$d/"
done
cp "$SRC/MissionEngine/src/conformance/PROVENANCE.md" "$CONF/PROVENANCE.md"
# Each .WFmasterX is a zip; extract its root *.WFmaster entry. On a duplicate
# package basename the first one found wins (a note is printed).
find "$SRC/Samples" -type f -name '*.WFmasterX' -print0 | sort -z | while IFS= read -r -d '' pkg; do
  base="$(basename "$pkg" .WFmasterX)"
  out="$SAMPLES/$base.WFmaster"
  if [ -e "$out" ]; then echo "NOTE: duplicate basename $base, keeping first ($pkg skipped)" >&2; continue; fi
  entry="$(unzip -Z1 "$pkg" | grep -v / | grep -i '\.WFmaster$' | head -n1)"
  if [ -z "$entry" ]; then echo "WARN: no root .WFmaster in $pkg" >&2; continue; fi
  unzip -p "$pkg" "$entry" > "$out"
  echo "sample: $base"
done
# The test kit cannot list a classpath directory inside an APK, so it reads these indexes: one
# path per line, relative to the directory, '/'-separated, byte-order sorted.
(cd "$CONF" && find . -type f -name '*.json' | sed 's|^\./||' | LC_ALL=C sort > index.txt)
(cd "$SAMPLES" && find . -maxdepth 1 -type f -name '*.WFmaster' | sed 's|^\./||' | LC_ALL=C sort > index.txt)
# Every sample package (any extension), flattened with names unchanged, for the :library tests.
# On a duplicate flattened name the first (byte-order) wins and a note is printed.
PKGS="$ROOT/library/src/testFixtures/resources/packages"
mkdir -p "$PKGS"
find "$PKGS" -maxdepth 1 -type f -delete
find "$SRC/Samples" -type f -print0 | LC_ALL=C sort -z | while IFS= read -r -d '' f; do
  name="$(basename "$f")"
  if [ -e "$PKGS/$name" ]; then echo "NOTE: duplicate package name $name, keeping first ($f skipped)" >&2; continue; fi
  cp "$f" "$PKGS/$name"
done
(cd "$PKGS" && find . -maxdepth 1 -type f ! -name index.txt | sed 's|^\./||' | LC_ALL=C sort > index.txt)
echo "packages: $(wc -l < "$PKGS/index.txt")"
echo "indexed: $(wc -l < "$CONF/index.txt") fixtures, $(wc -l < "$SAMPLES/index.txt") samples"
