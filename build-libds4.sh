#!/usr/bin/env bash
# Build libds4.dylib for ET4 WITHOUT modifying the (pristine) ds4 Makefile.
#
# ds4 upstream only links executables, but its normal build already produces the
# core engine objects. So we compile just those objects via ds4's own Makefile
# rules, then link them into a shared library here in the ET4 tree. The only ds4
# *source* change ET4 needs is the MSL-4.0 pin in ds4_metal.m (see ds4/ET4_PATCHES.md),
# which compiles into ds4_metal.o below.
#
# Re-run this after pulling/rebuilding ds4 (or just `rm native/libds4.dylib`).
set -euo pipefail

ET4_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DS4_DIR="${DS4_DIR:-/Users/kashif/code/ai/ds4}"
OUT="$ET4_DIR/native/libds4.dylib"
OBJS=(ds4.o ds4_distributed.o ds4_ssd.o ds4_metal.o)   # Darwin CORE_OBJS

mkdir -p "$ET4_DIR/native"

# Build just the core engine objects with ds4's own rules (no Makefile edits).
make -C "$DS4_DIR" "${OBJS[@]}"

# Link them into a dylib. Default symbol visibility keeps the ds4.h API exported;
# deps are the same system frameworks ds4's executables link.
cc -dynamiclib -install_name @rpath/libds4.dylib -o "$OUT" \
  "${OBJS[@]/#/$DS4_DIR/}" \
  -lm -pthread -framework Foundation -framework Metal

echo "built $OUT"
