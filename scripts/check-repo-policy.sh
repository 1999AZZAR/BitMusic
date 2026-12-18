#!/usr/bin/env bash
# Repository invariants enforced in CI (.github/workflows/check.yml, job "policy").
set -euo pipefail
cd "$(dirname "$0")/.."
fail=0
err() { echo "policy: $*" >&2; fail=1; }

# Desktop-only: no Android phone/TV modules, plugins or targets.
if grep -nE 'include\("?:(app|tv)"?\)' settings.gradle.kts; then
  err "Android phone/TV modules are not allowed; BitMusic is desktop-only"
fi
if grep -rnE 'com\.android\.(application|library)|androidTarget\(' --include='*.kts' .; then
  err "Android Gradle plugins or targets are not allowed; BitMusic is desktop-only"
fi

# No placeholder comments in shipped sources.
if grep -rnE '(//|/\*|#)[[:space:]]*(TODO|FIXME|XXX)\b' \
    --include='*.kt' --include='*.java' --include='*.cpp' --include='*.h' --include='*.go' \
    desktopApp desktopUi shared sharedUi native backend; then
  err "placeholder TODO/FIXME/XXX comments are not allowed"
fi

# Upstream attribution (GPLv3 fork of BitChord) must stay in the README.
grep -q 'https://github.com/kushagrasinghx/BitChord' README.md \
  || err "README.md must keep the upstream BitChord credit link"

exit "$fail"
