#!/usr/bin/env bash
# Run ET4 with a plain `java -cp` — no Gradle at run time, so the interactive REPL
# gets a real TTY (no daemon, no animated console repainting the prompt line).
#
#   ./run.sh                       # interactive multi-turn chat
#   ./run.sh --prompt='hi' --max=40
#   ./run.sh --think=high --temp=0.7
#
# Overrides: DS4_DIR, DS4_LIB, ET4_MODEL env vars (or pass --model/--lib through).
set -euo pipefail

ET4_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DS4_DIR="${DS4_DIR:-/Users/kashif/code/ai/ds4}"
DIST="$ET4_DIR/build/install/et4"
LIB="${DS4_LIB:-$ET4_DIR/native/libds4.dylib}"

# Build the engine shared library if missing (links ds4's core objects; ds4 source
# stays pristine apart from the documented MSL pin). Re-run build-libds4.sh after
# changing ds4.
[[ -f "$LIB" ]] || DS4_DIR="$DS4_DIR" "$ET4_DIR/build-libds4.sh"

# Assemble the runtime classpath. Gradle's own up-to-date check is content-based and
# fast (and correct across branch switches / dep bumps), so just always run it rather
# than a fragile mtime heuristic.
"$ET4_DIR/gradlew" -p "$ET4_DIR" -q installDist

# ds4 loads its Metal shader sources relative to CWD, so run from the ds4 checkout.
cd "$DS4_DIR"
exec java \
  --enable-native-access=ALL-UNNAMED \
  -Det4.lib="$LIB" \
  -Det4.model="${ET4_MODEL:-$DS4_DIR/ds4flash.gguf}" \
  -cp "$DIST/lib/*" \
  ai.et4.MainKt "$@"
