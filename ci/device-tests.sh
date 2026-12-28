#!/usr/bin/env bash
# Run every device test. Needs one connected device with Chrome and the built issuer example:
#   ci/device-tests.sh PATH/TO/authika/target/debug/examples/oidc
set -euo pipefail
issuer=${1:?issuer binary required}
"$issuer" &
pid=$!
results=({android,compose,sample}/build/outputs/androidTest-results)
finish() {
  # Print failed tests, because the reports are awkward to reach from a CI log.
  grep -rhE -B1 -A12 '<failure' --include='TEST-*.xml' "${results[@]}" 2>/dev/null | cut -c1-2000 || true
  kill "$pid" 2>/dev/null || true
  adb reverse --remove tcp:8081 2>/dev/null || true
}
trap finish EXIT

# Skip Chrome's first-run screens. The flags file only applies to the selected debug app.
adb shell 'echo "chrome --disable-fre --no-default-browser-check --no-first-run" > /data/local/tmp/chrome-command-line'
adb shell am set-debug-app --persistent com.android.chrome
adb reverse tcp:8081 tcp:8081
adb logcat -c

totals() {
  grep -rhoE '<testsuite name="[^"]*" tests="[0-9]+" failures="[0-9]+" errors="[0-9]+" skipped="[0-9]+"' \
    --include='TEST-*.xml' "${results[@]}" || true
}

runner=-Pandroid.testInstrumentationRunnerArguments
./gradlew :android:connectedDebugAndroidTest :compose:connectedDebugAndroidTest
./gradlew :sample:connectedDebugAndroidTest "$runner.notAnnotation=io.authika.android.sample.Offline"
totals
adb reverse --remove tcp:8081
./gradlew :sample:connectedDebugAndroidTest "$runner.annotation=io.authika.android.sample.Offline"
totals

# Nothing may log a token or verifier, and the SDK may not log a code. Older Android versions log the
# callback once when the browser starts CallbackActivity. The SDK cannot prevent that.
name='(code|token|access_token|refresh_token|code_verifier)'
secret="(^|[^A-Za-z0-9_-])$name\"?[=:]\"?[A-Za-z0-9_-]{43}([^A-Za-z0-9_-]|$)|eyJ[A-Za-z0-9_-]{20,}[.]eyJ"
if adb logcat -d | grep -E "$secret" |
  grep -vE 'Activity(Task)?Manager: START .* cmp=[^ ]*/io\.authika\.android\.CallbackActivity' |
  sed -E 's/[A-Za-z0-9_-]{43}/<redacted>/g' | cut -c1-300 | grep .; then
  echo 'Credential found in the device log' >&2
  exit 1
fi
