#!/bin/sh
# Instrumented tests against the fake OpenRouter (scripts/fakes/fake_openrouter.py) and the fake
# streaming speech server (scripts/fakes/fake_streaming.py): no provider calls, no money. The
# assistant's side of the link runs in the tests themselves (FakeLink). Uses ANDROID_SERIAL /
# ANDROID_ADB_SERVER_PORT from the environment, ADB for the adb binary, and DRIFT_TEST_PORT for the
# OpenRouter fake's port (default 8797); the streaming fake listens on the next one.
set -eu
cd "$(dirname "$0")/.."
PORT=${DRIFT_TEST_PORT:-8797}
LIVE_PORT=$((PORT + 1))
for p in "$PORT" "$LIVE_PORT"; do
    if lsof -iTCP:"$p" -sTCP:LISTEN >/dev/null 2>&1; then
        echo "Port $p is in use; set DRIFT_TEST_PORT." >&2
        exit 1
    fi
done
LOG=$(mktemp -t drift-fake-openrouter)
LIVE_LOG=$(mktemp -t drift-fake-streaming)
python3 scripts/fakes/fake_openrouter.py --port "$PORT" >"$LOG" 2>&1 &
FAKE=$!
python3 scripts/fakes/fake_streaming.py --port "$LIVE_PORT" >"$LIVE_LOG" 2>&1 &
LIVE_FAKE=$!
trap 'kill $FAKE $LIVE_FAKE 2>/dev/null; rm -f "$LOG" "$LIVE_LOG"' EXIT
sleep 1
ADB=${ADB:-adb}
"$ADB" reverse tcp:"$PORT" tcp:"$PORT"
"$ADB" reverse tcp:"$LIVE_PORT" tcp:"$LIVE_PORT"
if [ -z "${JAVA_HOME:-}" ]; then
    for jdk in "$PWD/.tools/jdk/Contents/Home" "$PWD/.tools/jdk-link/Contents/Home"; do
        if [ -d "$jdk" ]; then export JAVA_HOME="$jdk"; break; fi
    done
fi
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$PWD/.tools/gradle-user}"
./gradlew -PopenrouterUrl="http://127.0.0.1:$PORT/api/v1" -PanthropicUrl="http://127.0.0.1:$PORT" \
    -PassemblyaiUrl="ws://127.0.0.1:$LIVE_PORT/v3/ws" -PelevenlabsUrl="ws://127.0.0.1:$LIVE_PORT/v1/speech-to-text/realtime" \
    connectedDebugAndroidTest --console=plain "$@"
