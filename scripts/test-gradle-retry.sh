#!/usr/bin/env bash
# RPL-548 self-test for the Docker image Gradle retry wrapper. No Docker, no network.
# A fake `gradle` on PATH replays a scripted sequence of outcomes per call.
set -Eeuo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GATEWAY_COPY="$ROOT_DIR/gateway-app/docker/gradle-retry.sh"
CORE_COPY="$ROOT_DIR/platform-core/app/docker/gradle-retry.sh"
SCRIPT="$CORE_COPY"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }
pass() { echo "PASS: $*"; }

# Both Docker build contexts need their own copy (gateway-app vs platform-core context).
cmp -s "$GATEWAY_COPY" "$CORE_COPY" || fail "gateway-app and platform-core gradle-retry.sh differ"
pass "both build-context copies are identical"

# Fake gradle: outcome for call N is line N of $FAKE_STATE/seq (last line repeats).
mkdir -p "$WORK/bin"
cat > "$WORK/bin/gradle" <<'FAKE'
#!/bin/sh
state="$FAKE_STATE"
n=$(cat "$state/count" 2>/dev/null || echo 0)
n=$((n + 1))
echo "$n" > "$state/count"
total=$(wc -l < "$state/seq")
[ "$n" -gt "$total" ] && n="$total"
outcome=$(sed -n "${n}p" "$state/seq")
case "$outcome" in
  ok)      echo "BUILD SUCCESSFUL"; exit 0 ;;
  429)     echo "Could not GET 'https://repo.example/x.pom'. Received status code 429 from server: Too Many Requests"; echo "BUILD FAILED"; exit 1 ;;
  503)     echo "Could not GET 'https://repo.example/x.jar'. Received status code 503 from server"; echo "BUILD FAILED"; exit 1 ;;
  timeout) echo "Read timed out"; echo "BUILD FAILED"; exit 1 ;;
  compile) echo "src/main/java/A.java:3: error: cannot find symbol"; echo "BUILD FAILED"; exit 2 ;;
  *)       echo "unknown outcome $outcome"; exit 99 ;;
esac
FAKE
chmod 755 "$WORK/bin/gradle"

# run_case <name> <seq-lines...>; sets RC, CALLS, OUT
run_case() {
  local name="$1"; shift
  local state="$WORK/state-$name"
  mkdir -p "$state"
  printf '%s\n' "$@" > "$state/seq"
  set +e
  OUT="$(FAKE_STATE="$state" PATH="$WORK/bin:$PATH" GRADLE_RETRY_DELAY_1=0 GRADLE_RETRY_DELAY_2=0 \
        sh "$SCRIPT" --no-daemon bootJar 2>&1)"
  RC=$?
  set -e
  CALLS=$(cat "$state/count" 2>/dev/null || echo 0)
}

# 1. 429 once, then success -> retried once, exit 0.
run_case retry429 429 ok
[ "$RC" -eq 0 ] || fail "429 then ok: expected exit 0, got $RC"
[ "$CALLS" -eq 2 ] || fail "429 then ok: expected 2 gradle calls, got $CALLS"
grep -q "retryable dependency error on attempt 1 of 3" <<<"$OUT" || fail "429 then ok: retry log line missing"
grep -q "succeeded on attempt 2 of 3" <<<"$OUT" || fail "429 then ok: success-after-retry line missing"
pass "429 then success retries once and exits 0"

# 2. Read timeout then success -> retried, exit 0.
run_case timeout timeout ok
[ "$RC" -eq 0 ] && [ "$CALLS" -eq 2 ] || fail "timeout then ok: rc=$RC calls=$CALLS"
pass "read timeout is retried"

# 3. 503 then 429 then success -> 3 attempts, exit 0 (boundary: last attempt succeeds).
run_case mixed 503 429 ok
[ "$RC" -eq 0 ] && [ "$CALLS" -eq 3 ] || fail "503,429,ok: rc=$RC calls=$CALLS"
pass "5xx and 429 retries reach attempt 3 and can succeed"

# 4. Compile error -> no retry, original exit code 2 immediately.
run_case compile compile ok
[ "$RC" -eq 2 ] || fail "compile error: expected exit 2, got $RC"
[ "$CALLS" -eq 1 ] || fail "compile error: expected 1 gradle call (no retry), got $CALLS"
grep -q "not a retryable dependency error" <<<"$OUT" || fail "compile error: non-retry line missing"
pass "compile error fails on first attempt with original exit code"

# 5. 429 on all three attempts -> exit with original status after 3 calls.
run_case exhausted 429 429 429
[ "$RC" -eq 1 ] || fail "exhausted: expected original exit 1, got $RC"
[ "$CALLS" -eq 3 ] || fail "exhausted: expected 3 gradle calls, got $CALLS"
grep -q "retries exhausted" <<<"$OUT" || fail "exhausted: exhausted line missing"
pass "429 on all attempts fails after 3 calls with original exit code"

# 6. Success on first attempt -> exactly one call, no retry noise.
run_case clean ok
[ "$RC" -eq 0 ] && [ "$CALLS" -eq 1 ] || fail "clean: rc=$RC calls=$CALLS"
! grep -q "gradle-retry" <<<"$OUT" || fail "clean: unexpected retry log"
pass "first-attempt success runs once with no retry log"

# 7. Temp log dir is removed on exit (isolated TMPDIR, so no leftovers from other runs count).
mkdir -p "$WORK/tmpdir-cleanup" "$WORK/state-cleanup"
printf '%s\n' 429 ok > "$WORK/state-cleanup/seq"
TMPDIR="$WORK/tmpdir-cleanup" FAKE_STATE="$WORK/state-cleanup" PATH="$WORK/bin:$PATH" \
  GRADLE_RETRY_DELAY_1=0 GRADLE_RETRY_DELAY_2=0 sh "$SCRIPT" --no-daemon bootJar >/dev/null 2>&1
leftover=$(find "$WORK/tmpdir-cleanup" -mindepth 1 | wc -l)
[ "$leftover" -eq 0 ] || fail "temp log directory leaked ($leftover entries)"
pass "temp log directory is removed on exit"

echo "ALL PASS"
