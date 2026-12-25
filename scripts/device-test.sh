#!/bin/sh
# Instrumented tests against the fake OpenRouter (scripts/fakes/fake_openrouter.py): no
# provider calls, no money. Uses ANDROID_SERIAL /
# ANDROID_ADB_SERVER_PORT from the environment, ADB for the adb binary, and DRIFT_TEST_PORT for the
# fake's port (default 8797).
set -eu
cd "$(dirname "$0")/.."
PORT=${DRIFT_TEST_PORT:-8797}
for p in "$PORT"; do
    if lsof -iTCP:"$p" -sTCP:LISTEN >/dev/null 2>&1; then
        echo "Port $p is in use; set DRIFT_TEST_PORT." >&2
        exit 1
    fi
done
LOG=$(mktemp -t drift-fake-openrouter)
python3 scripts/fakes/fake_openrouter.py --port "$PORT" >"$LOG" 2>&1 &
FAKE=$!
trap 'kill $FAKE 2>/dev/null; rm -f "$LOG"' EXIT
sleep 1
ADB=${ADB:-adb}
"$ADB" reverse tcp:"$PORT" tcp:"$PORT"
if [ -z "${JAVA_HOME:-}" ]; then
    for jdk in "$PWD/.tools/jdk/Contents/Home" "$PWD/.tools/jdk-link/Contents/Home"; do
        if [ -d "$jdk" ]; then export JAVA_HOME="$jdk"; break; fi
    done
fi
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$PWD/.tools/gradle-user}"
./gradlew -PopenrouterUrl="http://127.0.0.1:$PORT/api/v1" -PanthropicUrl="http://127.0.0.1:$PORT" \
    connectedDebugAndroidTest --console=plain "$@"
