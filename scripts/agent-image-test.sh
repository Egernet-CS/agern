#!/usr/bin/env bash
# Tests the retry of the npm step in packaging/agent-image/Containerfile with a fake npm (no Docker, no network): it is
# tried again after a failure, gives up after four attempts, starts without what the failed
# attempt left behind, and asks for the pinned versions every time. The limit of
# agern-agent-image.service is tested on a systemd host (packaging/deb/runner-host-test.sh).
set -euo pipefail
cd "$(dirname "$0")/.."
f=packaging/agent-image/Containerfile
W=$(mktemp -d)
export W
trap 'rm -rf "$W"' EXIT
mkdir "$W/bin"
sed -n '/^ && n=1; until npm install/,/^    done/p' "$f" | sed '1s/^ && //; s/\\$//' | tr '\n' ' ' >"$W/step.sh"
grep -q 'until npm install.*done' "$W/step.sh" || { echo "FAIL  the npm step was not found in $f"; exit 1; }
# shellcheck disable=SC2016 # expanded by the fakes
{
    printf '#!/bin/sh\n[ "$1" != root ] || { echo "$W/modules"; exit 0; }\necho "$*" >>"$W/calls"\n[ ! -e "$W/modules/@openai/part" ] || { echo "npm ERR! code ENOTEMPTY" >&2; exit 1; }\nmkdir -p "$W/modules/@openai/part"\nn=$(wc -l <"$W/calls")\n[ "$n" -gt "$FAILURES" ] || { echo "npm error code ECONNRESET" >&2; exit 1; }\n' >"$W/bin/npm"
    printf '#!/bin/sh\necho "$1" >>"$W/sleeps"\n' >"$W/bin/sleep"
}
chmod +x "$W/bin/npm" "$W/bin/sleep"
fails=0
try() { # try FAILURES EXPECTED_STATUS EXPECTED_CALLS EXPECTED_PAUSES
    local rc=0 calls pauses
    rm -rf "$W/modules"; : >"$W/calls"; : >"$W/sleeps"
    FAILURES=$1 PATH="$W/bin:$PATH" CLAUDE_CODE_VERSION=1.2.3 CODEX_VERSION=4.5.6 sh -e "$W/step.sh" 2>/dev/null || rc=$?
    calls=$(grep -c '@anthropic-ai/claude-code@1.2.3 @openai/codex@4.5.6' "$W/calls" || true)
    pauses=$(tr '\n' ' ' <"$W/sleeps")
    if [ "$rc $calls $pauses" = "$2 $3 $4" ]; then echo "PASS  $1 failure(s): status $rc after $calls attempt(s)"
    else echo "FAIL  $1 failure(s): status $rc, $calls attempts, pauses '$pauses' (expected $2, $3, '$4')"; fails=$((fails + 1)); fi
}
try 0 0 1 ""
try 2 0 3 "15 30 "
try 99 1 4 "15 30 45 "
[ "$fails" = 0 ]
