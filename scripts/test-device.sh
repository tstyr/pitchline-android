#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
variant=${PITCHLINE_TEST_VARIANT:-compact}
case "$variant" in
    debug|compact) ;;
    *) echo 'PITCHLINE_TEST_VARIANT must be debug or compact' >&2; exit 1 ;;
esac
task_variant="${variant^}"
assets=()
if [[ -n ${PITCHLINE_OFFLINE_ASSETS:-} ]]; then
    assets+=("-PpitchlineOfflineAssets=$PITCHLINE_OFFLINE_ASSETS")
fi
adb install -r "app/build/outputs/apk/$variant/app-$variant.apk"
# ModelStore.prepare runs in the target app, exercising download and SHA-256
# verification without run-as or debuggable privileges.
# Keep runtime measurements in the workflow log even when an instrumentation assertion fails.
trap 'adb logcat -d -s PitchlineBenchmark:I "*:S" || true' EXIT
./gradlew --no-daemon -PpitchlineEmulator -PpitchlineTestBuildType="$variant" "${assets[@]}" ":app:connected${task_variant}AndroidTest"
