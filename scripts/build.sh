#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
cd "$ROOT"

MODE="${1:-debug}"
case "$MODE" in
  test)
    ./gradlew :core:test
    ;;
  debug)
    eval "$(python3 scripts/version.py dev)"
    ./gradlew :app:assembleDebug -PaatoVersionName="$VERSION_NAME" -PaatoVersionCode="$VERSION_CODE"
    ;;
  release)
    TAG="${2:-v$(cat AATO_VERSION)}"
    eval "$(python3 scripts/version.py stable "$TAG")"
    ./gradlew :app:assembleRelease -PaatoVersionName="$VERSION_NAME" -PaatoVersionCode="$VERSION_CODE"
    ;;
  *)
    echo "Usage: scripts/build.sh [test|debug|release [vX.Y.Z]]" >&2
    exit 1
    ;;
esac
