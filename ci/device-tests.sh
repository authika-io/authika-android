#!/usr/bin/env bash
# Run every device test. Needs one connected device with Chrome and the built issuer example:
#   ci/device-tests.sh PATH/TO/authika/target/debug/examples/oidc
set -euo pipefail
issuer=${1:?issuer binary required}
"$issuer" &
pid=$!
trap 'kill "$pid" 2>/dev/null || true; adb reverse --remove tcp:8081 2>/dev/null || true' EXIT

# Skip Chrome's first-run screens. The flags file only applies to the selected debug app.
adb shell 'echo "chrome --disable-fre --no-default-browser-check --no-first-run" > /data/local/tmp/chrome-command-line'
adb shell am set-debug-app --persistent com.android.chrome
adb reverse tcp:8081 tcp:8081
adb logcat -c

runner=-Pandroid.testInstrumentationRunnerArguments
./gradlew :android:connectedDebugAndroidTest :compose:connectedDebugAndroidTest
./gradlew :sample:connectedDebugAndroidTest "$runner.notAnnotation=io.authika.android.sample.Offline"
adb reverse --remove tcp:8081
./gradlew :sample:connectedDebugAndroidTest "$runner.annotation=io.authika.android.sample.Offline"

# Neither the SDK nor the system may log a callback code or a token.
if adb logcat -d | grep -E '(code|token|verifier)"?[=:]"?[A-Za-z0-9_-]{43}' | cut -c1-60; then
  echo 'Credential found in the device log' >&2
  exit 1
fi
