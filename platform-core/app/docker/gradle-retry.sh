#!/bin/sh
# RPL-548: bounded retry for Gradle dependency-fetch failures inside Docker image builds.
# Usage (in Dockerfile RUN): sh /usr/local/bin/gradle-retry.sh --no-daemon <gradle tasks...>
#
# - Retries (max 3 attempts) only when the log shows a registry 429/5xx or a network timeout/reset.
# - Any other failure (compile error, test failure, bad config) exits on the first attempt.
# - The final failing attempt exits with the original Gradle exit status.
# - Pattern matches the test-stage retry in .github/workflows/dev-ecs-release.yml (PR #127).
# - Log lives in a temp dir removed on exit, so it never lands in an image layer.
# POSIX sh only: the Gradle base images ship dash, not bash.
set -u

RETRY_PATTERN='status code (429|5[0-9][0-9])|Too Many Requests|Read timed out|Connect timed out|Connection reset'
MAX_ATTEMPTS=3
# Backoff before attempt 2 and attempt 3. Overridable for the offline self-test only.
DELAY_1="${GRADLE_RETRY_DELAY_1:-20}"
DELAY_2="${GRADLE_RETRY_DELAY_2:-60}"

log_dir="$(mktemp -d)" || exit 1
trap 'rm -rf "$log_dir"' EXIT

attempt=1
while :; do
    log="$log_dir/gradle-attempt-$attempt.log"
    status=0
    gradle "$@" > "$log" 2>&1 || status=$?
    cat "$log"

    if [ "$status" -eq 0 ]; then
        if [ "$attempt" -gt 1 ]; then
            echo "gradle-retry: succeeded on attempt $attempt of $MAX_ATTEMPTS" >&2
        fi
        exit 0
    fi

    if [ "$attempt" -ge "$MAX_ATTEMPTS" ]; then
        echo "gradle-retry: failed on attempt $attempt of $MAX_ATTEMPTS (exit $status), retries exhausted" >&2
        exit "$status"
    fi

    if ! grep -Eq "$RETRY_PATTERN" "$log"; then
        echo "gradle-retry: failed on attempt $attempt (exit $status), not a retryable dependency error" >&2
        exit "$status"
    fi

    if [ "$attempt" -eq 1 ]; then
        delay="$DELAY_1"
    else
        delay="$DELAY_2"
    fi
    echo "gradle-retry: retryable dependency error on attempt $attempt of $MAX_ATTEMPTS (exit $status), retrying in ${delay}s" >&2
    sleep "$delay"
    attempt=$((attempt + 1))
done
